package demo.article;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.monadrome.parallelinscope.BatchOptions;
import io.github.monadrome.parallelinscope.Par;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.TaskBatchResult;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

class F1_CpuTaskQueuingTest {

    private static final int POOL_SIZE = 2;
    private static final int TASK_COUNT = 20;
    private static final int COMPUTE_ITERATIONS = 3000;

    /** 模拟 CPU 密集计算：确定性哈希迭代。 */
    private long cpuIntensiveWork(int input) {
        long hash = input;
        for (int i = 0; i < COMPUTE_ITERATIONS; i++) {
            hash = hash * 31 + i;
            hash ^= (hash >>> 16);
        }
        return hash;
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void problem_cpuTasksQueuedInFixedThreadPool() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(POOL_SIZE);
        try {
            long mainThreadId = Thread.currentThread().getId();
            AtomicInteger poolThreadTaskCount = new AtomicInteger(0);
            AtomicInteger mainThreadTaskCount = new AtomicInteger(0);

            CountDownLatch started = new CountDownLatch(TASK_COUNT);
            CountDownLatch gate = new CountDownLatch(1);

            List<Future<Long>> futures = IntStream.range(0, TASK_COUNT)
                    .mapToObj(i -> pool.submit(() -> {
                        started.countDown();
                        try {
                            gate.await(30, TimeUnit.SECONDS);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                        long tid = Thread.currentThread().getId();
                        if (tid == mainThreadId) {
                            mainThreadTaskCount.incrementAndGet();
                        } else {
                            poolThreadTaskCount.incrementAndGet();
                        }
                        return cpuIntensiveWork(i);
                    }))
                    .collect(Collectors.toList());

            // 只有先取得线程的任务能递减 started。放开 gate 前，其他任务仍在排队。
            started.await(10, TimeUnit.SECONDS);
            Thread.sleep(200);

            int queueSize = ((ThreadPoolExecutor) pool).getQueue().size();
            assertThat(queueSize)
                    .as("CPU 任务全部堆积在队列中，队列深度 ≈ %d", TASK_COUNT - POOL_SIZE)
                    .isGreaterThan(TASK_COUNT - POOL_SIZE - 2);

            gate.countDown();
            for (Future<Long> f : futures) {
                f.get(30, TimeUnit.SECONDS);
            }

            assertThat(poolThreadTaskCount.get()).as("所有 CPU 任务都在池线程上排队执行").isEqualTo(TASK_COUNT);
            assertThat(mainThreadTaskCount.get()).as("主线程空等——CPU 任务全在队列里排队").isZero();
        } finally {
            pool.shutdownNow();
        }
    }

    /** 这里测量同时执行的任务数，已提交的任务仍可能短暂排队。 */
    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void solution_cpuTaskWithParMapSlidingWindow() throws Exception {
        int poolSize = 4;
        int parallelism = 2;

        ExecutorService pool = Executors.newFixedThreadPool(poolSize);
        ParRuntime config = ParRuntime.builder()
                .register(ParId.of("cpu-pool"), pool)
                .defaultPar(ParId.of("cpu-pool"))
                .build();
        Par par = config.defaultPar();

        try {
            AtomicInteger concurrency = new AtomicInteger(0);
            AtomicInteger maxConcurrency = new AtomicInteger(0);

            List<Integer> input = IntStream.range(0, TASK_COUNT).boxed().collect(Collectors.toList());

            BatchOptions options = BatchOptions.timeout("cpu-compute", java.time.Duration.ofMillis(30000))
                    .parallelism(parallelism);

            TaskBatchResult<Long> result = par.map(
                    input,
                    i -> {
                        int cur = concurrency.incrementAndGet();
                        maxConcurrency.updateAndGet(prev -> Math.max(prev, cur));
                        try {
                            return cpuIntensiveWork(i);
                        } finally {
                            concurrency.decrementAndGet();
                        }
                    },
                    options);

            for (int i = 0;
                    i
                            < result.results().stream()
                                    .map(io.github.monadrome.parallelinscope.ImmediateResult::asFuture)
                                    .collect(java.util.stream.Collectors.toList())
                                    .size();
                    i++) {
                result.results().stream()
                        .map(io.github.monadrome.parallelinscope.ImmediateResult::asFuture)
                        .collect(java.util.stream.Collectors.toList())
                        .get(i)
                        .get(30, TimeUnit.SECONDS);
            }

            assertThat(maxConcurrency.get())
                    .as("CPU 任务并发度受控: parallelism=%d, 最大并发=%d", parallelism, maxConcurrency.get())
                    .isLessThanOrEqualTo(parallelism + 1);

        } finally {
            pool.shutdownNow();
        }
    }
}

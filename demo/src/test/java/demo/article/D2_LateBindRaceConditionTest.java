package demo.article;

import static org.assertj.core.api.Assertions.assertThat;

import com.google.common.util.concurrent.FluentFuture;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.ListeningExecutorService;
import com.google.common.util.concurrent.MoreExecutors;
import io.github.monadrome.parallelinscope.BatchOptions;
import io.github.monadrome.parallelinscope.Par;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.TaskBatchResult;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** 逐项计时会产生不同的截止时间。批次在首次提交前为所有元素绑定同一截止时间。 */
class D2_LateBindRaceConditionTest {

    private static final int TASK_COUNT = 8;
    private static final int PARALLELISM = 2;
    private static final long TASK_SLEEP_MS = 1200;

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void problem_perTaskTimeoutStarvesLateTasks() throws Exception {
        ExecutorService rawPool = Executors.newFixedThreadPool(PARALLELISM + 1);
        ListeningExecutorService pool = MoreExecutors.listeningDecorator(rawPool);
        ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor();

        long perTaskTimeoutMs = 2000;

        try {
            AtomicInteger successCount = new AtomicInteger(0);
            AtomicInteger timeoutCount = new AtomicInteger(0);
            List<ListenableFuture<String>> futures = new ArrayList<>();

            for (int i = 0; i < TASK_COUNT; i++) {
                final int taskId = i;

                ListenableFuture<String> raw = pool.submit(() -> {
                    Thread.sleep(TASK_SLEEP_MS);
                    return "task-" + taskId;
                });

                // 排队也会消耗该项的超时预算。
                FluentFuture<String> withTimeout =
                        FluentFuture.from(raw).withTimeout(perTaskTimeoutMs, TimeUnit.MILLISECONDS, timer);
                futures.add(withTimeout);

                // 错开提交时间，使各项截止时间不同。
                Thread.sleep(100);
            }

            for (ListenableFuture<String> f : futures) {
                try {
                    f.get(15, TimeUnit.SECONDS);
                    successCount.incrementAndGet();
                } catch (ExecutionException e) {
                    if (e.getCause() instanceof TimeoutException) {
                        timeoutCount.incrementAndGet();
                    }
                } catch (TimeoutException e) {
                    timeoutCount.incrementAndGet();
                }
            }

            assertThat(successCount.get())
                    .as("Only early tasks should succeed; later tasks timeout before execution starts")
                    .isGreaterThan(0)
                    .isLessThan(TASK_COUNT);

            assertThat(timeoutCount.get())
                    .as("Later tasks should fail with TimeoutException due to per-task timeout starvation")
                    .isGreaterThan(0);

        } finally {
            timer.shutdownNow();
            pool.shutdownNow();
        }
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void solution_unifiedBatchTimeout() throws Exception {
        // 并行度为 2 时约需四轮，每轮休眠 1.2 秒。整批预算还要留出调度余量。
        long batchTimeoutMs = 8000;

        ExecutorService rawPool = Executors.newFixedThreadPool(PARALLELISM + 1);
        ParRuntime config = ParRuntime.builder()
                .register(ParId.of("test-pool"), rawPool)
                .defaultPar(ParId.of("test-pool"))
                .build();
        Par par = config.defaultPar();

        try {
            List<Integer> items = IntStream.range(0, TASK_COUNT).boxed().collect(Collectors.toList());

            BatchOptions options = BatchOptions.timeout(
                            "unified-timeout-test", java.time.Duration.ofMillis(batchTimeoutMs))
                    .parallelism(PARALLELISM);

            long startTime = System.currentTimeMillis();

            TaskBatchResult<String> result = par.map(
                    items,
                    taskId -> {
                        try {
                            Thread.sleep(TASK_SLEEP_MS);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            throw new RuntimeException(e);
                        }
                        return "task-" + taskId;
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
                        .get(15, TimeUnit.SECONDS);
            }

            long totalElapsed = System.currentTimeMillis() - startTime;

            String report = result.reportString();
            assertThat(report)
                    .as("All tasks should succeed with batch timeout %dms: %s", batchTimeoutMs, report)
                    .contains("SUCCESS:" + TASK_COUNT);

            assertThat(totalElapsed)
                    .as("Total elapsed time (%dms) should be within batch timeout (%dms)", totalElapsed, batchTimeoutMs)
                    .isLessThan(batchTimeoutMs);

        } finally {
            rawPool.shutdownNow();
        }
    }
}

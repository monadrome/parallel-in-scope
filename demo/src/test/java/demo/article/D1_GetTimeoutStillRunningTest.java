package demo.article;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.monadrome.parallelinscope.BatchOptions;
import io.github.monadrome.parallelinscope.Par;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.TaskBatchResult;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** 每次 get(timeout) 单独计时。批次截止时间由所有任务共享。 */
public class D1_GetTimeoutStillRunningTest {

    private ExecutorService pool;
    private Par par;

    @BeforeEach
    void setUp() {
        pool = Executors.newFixedThreadPool(2);
        ParRuntime config = ParRuntime.builder()
                .register(ParId.of("test-pool"), pool)
                .defaultPar(ParId.of("test-pool"))
                .build();
        par = config.defaultPar();
    }

    @AfterEach
    void tearDown() {
        pool.shutdownNow();
    }

    @Test
    void futureGet_timeout_taskStillRunning() throws Exception {
        AtomicBoolean task1Completed = new AtomicBoolean(false);
        AtomicBoolean task2Completed = new AtomicBoolean(false);

        Future<?> future1 = pool.submit(() -> {
            try {
                Thread.sleep(3000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            task1Completed.set(true);
            return "task1";
        });

        Future<?> future2 = pool.submit(() -> {
            try {
                Thread.sleep(3000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            task2Completed.set(true);
            return "task2";
        });

        try {
            future1.get(500, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            // 预期：调用者收到超时异常
        }

        try {
            future2.get(500, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            // 预期：调用者收到超时异常
        }

        assertThat(task1Completed.get()).isFalse();
        assertThat(task2Completed.get()).isFalse();

        // get 超时后，原有任务仍占用工作线程，直到自然结束。
        future1.get(5, TimeUnit.SECONDS);
        future2.get(5, TimeUnit.SECONDS);

        assertThat(task1Completed.get()).isTrue();
        assertThat(task2Completed.get()).isTrue();
    }

    @Test
    void parMap_withTimeout_cancelsTasks() throws Exception {
        AtomicBoolean task1Completed = new AtomicBoolean(false);
        AtomicBoolean task2Completed = new AtomicBoolean(false);

        BatchOptions opts = BatchOptions.timeout("cancel-demo", java.time.Duration.ofMillis(500))
                .parallelism(2);

        List<Integer> input = Arrays.asList(1, 2);
        TaskBatchResult<Integer> result = par.map(
                input,
                x -> {
                    try {
                        Thread.sleep(3000);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        if (x == 1) task1Completed.set(false);
                        else task2Completed.set(false);
                        throw new RuntimeException("Task cancelled", e);
                    }
                    if (x == 1) task1Completed.set(true);
                    else task2Completed.set(true);
                    return x;
                },
                opts);

        Thread.sleep(2000);

        assertThat(task1Completed.get()).isFalse();
        assertThat(task2Completed.get()).isFalse();

        for (Future<Integer> future : result.results().stream()
                .map(io.github.monadrome.parallelinscope.ImmediateResult::asFuture)
                .collect(java.util.stream.Collectors.toList())) {
            assertThat(future.isCancelled() || future.isDone()).isTrue();
        }
    }
}

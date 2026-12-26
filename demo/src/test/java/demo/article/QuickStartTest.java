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
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

class QuickStartTest {

    private ExecutorService pool;
    private Par par;

    @BeforeEach
    void setUp() {
        // 步骤 1：注册线程池。
        pool = Executors.newFixedThreadPool(4);
        ParRuntime config = ParRuntime.builder()
                .register(ParId.of("my-pool"), pool)
                .defaultPar(ParId.of("my-pool"))
                .build();
        par = config.defaultPar();
    }

    @AfterEach
    void tearDown() {
        pool.shutdownNow();
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void quickStart_walkthrough() {
        List<Integer> numbers = Arrays.asList(1, 2, 3);

        // ---- 步骤 2：最小示例 ----
        BatchOptions minimalOpts = BatchOptions.timeout("square", java.time.Duration.ofMillis(5000));
        TaskBatchResult<Integer> result1 =
                par.batch(minimalOpts).map(numbers, n -> n * n).runAll();

        assertThat(result1.valuesOrThrow()).containsExactly(1, 4, 9);

        // ---- 步骤 3：设置超时 ----
        BatchOptions timeoutOpts = BatchOptions.timeout("square", java.time.Duration.ofMillis(500));
        TaskBatchResult<Integer> result2 =
                par.batch(timeoutOpts).map(numbers, n -> n * n).runAll();

        for (Integer value : result2.valuesOrThrow()) {
            assertThat(value).isPositive();
        }

        // ---- 步骤 4：控制并发度 ----
        BatchOptions limitedOpts = BatchOptions.timeout("process", java.time.Duration.ofMillis(5000))
                .parallelism(2);
        List<Integer> bigList = Arrays.asList(1, 2, 3, 4, 5, 6, 7, 8);
        TaskBatchResult<Integer> result3 =
                par.batch(limitedOpts).map(bigList, n -> n * 2).runAll();

        List<Integer> expected = Arrays.asList(2, 4, 6, 8, 10, 12, 14, 16);
        assertThat(result3.valuesOrThrow()).containsExactlyElementsOf(expected);

        // ---- 步骤 5：查看结果 ----
        String report = result3.reportString();
        assertThat(report).contains("SUCCESS:8");

        assertThat(result3.terminationKindCounts())
                .containsEntry(io.github.monadrome.parallelinscope.TaskTermination.Kind.SUCCESS, 8);
        assertThat(result3.failedTaskResult()).isEmpty();
    }
}

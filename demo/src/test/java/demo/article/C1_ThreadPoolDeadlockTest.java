package demo.article;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.monadrome.parallelinscope.BatchOptions;
import io.github.monadrome.parallelinscope.Par;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.TaskBatchResult;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.Test;

class C1_ThreadPoolDeadlockTest {

    @Test
    void testDeadlockWithVanillaFixedThreadPool() {
        ExecutorService pool = Executors.newFixedThreadPool(1);
        try {
            Future<String> outer = pool.submit(() -> {
                Future<String> inner = pool.submit(() -> "inner-result");
                // 外层占住唯一的工作线程，直到等待超时，子任务才有机会运行。
                return inner.get(2, TimeUnit.SECONDS);
            });

            // 外层 future 用 ExecutionException 包装内层 get 的超时。
            assertThatThrownBy(() -> outer.get(5, TimeUnit.SECONDS))
                    .isInstanceOf(ExecutionException.class)
                    .hasCauseInstanceOf(TimeoutException.class);

        } finally {
            pool.shutdownNow();
        }
    }

    /** 内层工作使用独立的池，无需等外层让出线程。 */
    @Test
    void testNestedParMapWithSeparatePoolsNoDeadlock() {
        ExecutorService outerPool = Executors.newFixedThreadPool(2);
        ExecutorService innerPool = Executors.newCachedThreadPool();

        try {
            ParRuntime config = ParRuntime.builder()
                    .register(ParId.of("outer-pool"), outerPool)
                    .register(ParId.of("inner-pool"), innerPool)
                    .defaultPar(ParId.of("outer-pool"))
                    .build();
            Par par = config.par(ParId.of("outer-pool"));
            Par innerPar = config.par(ParId.of("inner-pool"));

            BatchOptions outerOpts = BatchOptions.timeout("outer-task", java.time.Duration.ofMillis(10_000))
                    .parallelism(2);

            List<Integer> items = Arrays.asList(1, 2, 3, 4);
            TaskBatchResult<String> result = par.map(
                    items,
                    item -> {
                        BatchOptions innerOpts = BatchOptions.timeout("inner-task", java.time.Duration.ofMillis(5_000))
                                .parallelism(2);

                        List<String> subItems = Arrays.asList("a", "b");
                        TaskBatchResult<String> innerResult = innerPar.map(
                                subItems,
                                sub -> {
                                    return item + "-" + sub;
                                },
                                innerOpts);

                        StringBuilder sb = new StringBuilder();
                        for (int i = 0;
                                i
                                        < innerResult.results().stream()
                                                .map(io.github.monadrome.parallelinscope.ImmediateResult::asFuture)
                                                .collect(java.util.stream.Collectors.toList())
                                                .size();
                                i++) {
                            if (i > 0) sb.append(",");
                            try {
                                sb.append(innerResult.results().stream()
                                        .map(io.github.monadrome.parallelinscope.ImmediateResult::asFuture)
                                        .collect(java.util.stream.Collectors.toList())
                                        .get(i)
                                        .get(5, TimeUnit.SECONDS));
                            } catch (Exception e) {
                                sb.append("error");
                            }
                        }
                        return "outer-" + item + "[" + sb.toString() + "]";
                    },
                    outerOpts);

            assertThatCode(() -> {
                        for (int i = 0;
                                i
                                        < result.results().stream()
                                                .map(io.github.monadrome.parallelinscope.ImmediateResult::asFuture)
                                                .collect(java.util.stream.Collectors.toList())
                                                .size();
                                i++) {
                            String value = result.results().stream()
                                    .map(io.github.monadrome.parallelinscope.ImmediateResult::asFuture)
                                    .collect(java.util.stream.Collectors.toList())
                                    .get(i)
                                    .get(10, TimeUnit.SECONDS);
                            assertThat(value).startsWith("outer-");
                        }
                    })
                    .doesNotThrowAnyException();

        } finally {
            outerPool.shutdownNow();
            innerPool.shutdownNow();
        }
    }
}

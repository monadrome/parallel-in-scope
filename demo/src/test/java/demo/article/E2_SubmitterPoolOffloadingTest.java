package demo.article;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.monadrome.parallelinscope.BatchOptions;
import io.github.monadrome.parallelinscope.Par;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.TaskBatchResult;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.Test;

public class E2_SubmitterPoolOffloadingTest {

    @Test
    void naiveSlidingWindow_deadlocksWhenPoolSizeEqualsParallelism() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(1);
        try {
            ExecutorCompletionService<Integer> ecs = new ExecutorCompletionService<>(pool);

            Callable<Integer> task = () -> {
                try {
                    Thread.sleep(100);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return 1;
            };

            ecs.submit(task);

            Future<?> scheduler = pool.submit(() -> {
                try {
                    for (int i = 1; i < 3; i++) {
                        ecs.take(); // 第二次等待占住唯一的工作线程，刚提交的任务无法开始。
                        ecs.submit(task);
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });

            assertThatThrownBy(() -> scheduler.get(2, TimeUnit.SECONDS)).isInstanceOf(TimeoutException.class);

        } finally {
            pool.shutdownNow();
        }
    }

    /** 调用线程提交初始窗口，完成事件触发补交，单个工作线程也能依次处理输入。 */
    @Test
    void parMap_schedulingOffloadedToSubmitterPool() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(1);
        try {
            ParRuntime config = ParRuntime.builder()
                    .register(ParId.of("test-pool"), pool)
                    .defaultPar(ParId.of("test-pool"))
                    .build();
            Par par = config.defaultPar();

            BatchOptions opts = BatchOptions.timeout("offload-demo", java.time.Duration.ofMillis(5000))
                    .parallelism(1);

            List<Integer> input = Arrays.asList(1, 2, 3);

            TaskBatchResult<Integer> result = par.map(
                    input,
                    x -> {
                        try {
                            Thread.sleep(100);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                        return x * 2;
                    },
                    opts);

            List<Integer> results = new ArrayList<>();
            for (Future<Integer> f : result.results().stream()
                    .map(io.github.monadrome.parallelinscope.ImmediateResult::asFuture)
                    .collect(java.util.stream.Collectors.toList())) {
                results.add(f.get(5, TimeUnit.SECONDS));
            }

            assertThat(results).containsExactlyInAnyOrder(2, 4, 6);

        } finally {
            pool.shutdownNow();
        }
    }
}

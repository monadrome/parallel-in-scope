package demo.article;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.monadrome.parallelinscope.BatchOptions;
import io.github.monadrome.parallelinscope.Par;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.TaskBatchResult;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** 演示堆栈采集的成本。耗时受运行环境影响。 */
public class A3_LeanVsFatExceptionTest {

    private ExecutorService pool;
    private Par par;

    @BeforeEach
    void setUp() {
        pool = Executors.newFixedThreadPool(4);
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
    void fillInStackTrace_isExpensive() {
        int count = 10000;

        long start = System.nanoTime();
        for (int i = 0; i < count; i++) {
            // 普通异常在构造时采集堆栈。
            CancellationException e = new CancellationException("task-" + i + " cancelled");
            if (e.getMessage() == null) {
                throw new RuntimeException("unreachable");
            }
        }
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);

        System.out.println("Standard exceptions (10000): " + elapsedMs + " ms");
        assertThat(elapsedMs).isGreaterThan(0);
    }

    @Test
    void leanException_skipsStackTrace() {
        int count = 10000;

        // 这里模拟 LeanCancellationException 跳过堆栈采集的做法。
        long start = System.nanoTime();
        for (int i = 0; i < count; i++) {
            CancellationException e = new CancellationException("task-" + i + " cancelled") {
                @Override
                public synchronized Throwable fillInStackTrace() {
                    return this;
                }
            };
            e.setStackTrace(new StackTraceElement[0]);
            if (e.getMessage() == null) {
                throw new RuntimeException("unreachable");
            }
        }
        long leanMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);

        System.out.println("Lean exceptions (10000): " + leanMs + " ms");
        assertThat(leanMs).isLessThan(100);
    }

    @Test
    void parMap_withShortTimeout_completesEfficiently() {
        BatchOptions opts = BatchOptions.timeout("lean-cancel-demo", java.time.Duration.ofMillis(200))
                .parallelism(4);

        List<Integer> items = IntStream.rangeClosed(1, 100).boxed().collect(Collectors.toList());

        long start = System.currentTimeMillis();
        TaskBatchResult<String> result = par.batch(opts)
                .map(items, id -> {
                    try {
                        Thread.sleep(5000);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    return "done-" + id;
                })
                .runAll();

        try {
            Thread.sleep(3000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }

        long elapsed = System.currentTimeMillis() - start;

        assertThat(elapsed).isLessThan(10000);
        System.out.println("Batch of 100 tasks with 200ms timeout: " + elapsed + " ms");
    }
}

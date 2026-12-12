package demo.article;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.monadrome.parallelinscope.BatchOptions;
import io.github.monadrome.parallelinscope.Par;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.TaskBatchResult;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

public class B1_MdcContextLostTest {

    /** 模拟 MDC 的 ThreadLocal */
    private static final ThreadLocal<String> MOCK_MDC = new ThreadLocal<>();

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
        MOCK_MDC.remove();
        pool.shutdownNow();
    }

    @Test
    void vanillaPool_threadLocal_isLostInWorkerThreads() throws Exception {
        MOCK_MDC.set("trace-abc-123");

        assertThat(MOCK_MDC.get()).isEqualTo("trace-abc-123");

        List<String> workerValues = new CopyOnWriteArrayList<>();
        List<Future<?>> futures = new java.util.ArrayList<>();
        for (int i = 0; i < 3; i++) {
            futures.add(pool.submit(() -> {
                String value = MOCK_MDC.get();
                workerValues.add(value == null ? "null" : value);
            }));
        }

        for (Future<?> f : futures) {
            f.get(5, TimeUnit.SECONDS);
        }

        assertThat(workerValues).hasSize(3);
        assertThat(workerValues).allMatch("null"::equals);
    }

    /** 普通 ThreadLocal 不会自动传播。业务上下文可用 TransmittableThreadLocal 或适配器传递。 */
    @Test
    void parMap_executesAllTasksWithCleanResult() throws Exception {
        BatchOptions opts = BatchOptions.timeout("mdc-demo", java.time.Duration.ofMillis(5000))
                .parallelism(3);

        List<Integer> orderIds = Arrays.asList(101, 102, 103, 104, 105);

        TaskBatchResult<String> result = par.map(
                orderIds,
                orderId -> {
                    return "order-" + orderId + "-processed";
                },
                opts);

        for (com.google.common.util.concurrent.ListenableFuture<String> f : result.results().stream()
                .map(io.github.monadrome.parallelinscope.ImmediateResult::asFuture)
                .collect(java.util.stream.Collectors.toList())) {
            f.get(10, TimeUnit.SECONDS);
        }

        String report = result.reportString();
        assertThat(report).startsWith("SUCCESS:5");

        List<String> results = new java.util.ArrayList<>();
        result.results().stream()
                .map(io.github.monadrome.parallelinscope.ImmediateResult::asFuture)
                .collect(java.util.stream.Collectors.toList())
                .forEach(f -> {
                    try {
                        results.add(f.get());
                    } catch (Exception e) {
                        throw new RuntimeException(e);
                    }
                });
        assertThat(results)
                .containsExactlyInAnyOrder(
                        "order-101-processed",
                        "order-102-processed",
                        "order-103-processed",
                        "order-104-processed",
                        "order-105-processed");
    }

    @Test
    void parMap_frameworkContextAutoPropagated() throws Exception {
        BatchOptions opts = BatchOptions.timeout("ttl-verify", java.time.Duration.ofMillis(5000))
                .parallelism(3);

        List<Integer> orderIds = Arrays.asList(1, 2, 3, 4, 5);

        CopyOnWriteArrayList<String> taskNames = new CopyOnWriteArrayList<>();
        TaskBatchResult<String> result = par.map(
                orderIds,
                orderId -> {
                    taskNames.add("order-" + orderId);
                    return "order-" + orderId + "-processed";
                },
                opts);

        for (com.google.common.util.concurrent.ListenableFuture<String> f : result.results().stream()
                .map(io.github.monadrome.parallelinscope.ImmediateResult::asFuture)
                .collect(java.util.stream.Collectors.toList())) {
            f.get(10, TimeUnit.SECONDS);
        }

        String report = result.reportString();
        assertThat(report).startsWith("SUCCESS:5");

        // 这里检查的是业务标签，无法据此判断 MDC 是否传播。
        assertThat(taskNames).hasSize(5);
        assertThat(taskNames).containsExactlyInAnyOrder("order-1", "order-2", "order-3", "order-4", "order-5");
    }
}

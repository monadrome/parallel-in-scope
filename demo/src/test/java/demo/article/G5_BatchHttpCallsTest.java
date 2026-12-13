package demo.article;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.monadrome.parallelinscope.BatchOptions;
import io.github.monadrome.parallelinscope.CancellationReason;
import io.github.monadrome.parallelinscope.Par;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.TaskBatchResult;
import io.github.monadrome.parallelinscope.TaskTermination;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** 模拟支付请求失败，比较 allOf 和默认快速失败策略对同伴任务的影响。 */
public class G5_BatchHttpCallsTest {

    private ExecutorService pool;

    @BeforeEach
    void setUp() {
        pool = Executors.newFixedThreadPool(4);
    }

    @AfterEach
    void tearDown() {
        pool.shutdownNow();
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void allOf_noFailFast_allTasksRunDespiteEarlyFailure() throws Exception {
        List<String> services = Arrays.asList(
                "order",
                "user",
                "payment",
                "inventory",
                "notification",
                "billing",
                "shipping",
                "review",
                "recommendation",
                "analytics");

        AtomicInteger completedCount = new AtomicInteger(0);

        List<CompletableFuture<String>> futures = services.stream()
                .map(svc -> CompletableFuture.supplyAsync(
                        () -> {
                            try {
                                if ("payment".equals(svc)) {
                                    throw new RuntimeException("payment service unavailable");
                                }
                                Thread.sleep(300);
                                completedCount.incrementAndGet();
                                return svc + ":ok";
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                                return svc + ":interrupted";
                            }
                        },
                        pool))
                .collect(Collectors.toList());

        // allOf 等所有任务完成——即使 payment 早就失败了
        long start = System.currentTimeMillis();
        Throwable caught = null;
        try {
            CompletableFuture.allOf(futures.toArray(new CompletableFuture[0])).join();
        } catch (Exception e) {
            caught = (e instanceof java.util.concurrent.CompletionException) ? e.getCause() : e;
        }
        long elapsed = System.currentTimeMillis() - start;

        assertThat(caught).isInstanceOf(RuntimeException.class);
        assertThat(caught.getMessage()).contains("payment service unavailable");

        assertThat(completedCount.get())
                .as("allOf has no fail-fast: all 9 non-failing tasks still completed")
                .isEqualTo(9);

        assertThat(elapsed)
                .as("All tasks ran in parallel (4-thread pool), but no cancellation")
                .isLessThan(2000);
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void parMap_batchHttpCalls_failFastCancelsSiblings() throws Exception {
        ParRuntime config = ParRuntime.builder()
                .register(ParId.of("test-pool"), pool)
                .defaultPar(ParId.of("test-pool"))
                .build();
        Par par = config.defaultPar();

        List<String> services = Arrays.asList(
                "order",
                "user",
                "payment",
                "inventory",
                "notification",
                "billing",
                "shipping",
                "review",
                "recommendation",
                "analytics");

        BatchOptions opts = BatchOptions.timeout("batch-http", java.time.Duration.ofMillis(5000))
                .parallelism(4);

        AtomicInteger completedCount = new AtomicInteger(0);

        TaskBatchResult<String> result = par.map(
                services,
                svc -> {
                    try {
                        if ("payment".equals(svc)) {
                            throw new RuntimeException("payment service unavailable");
                        }
                        Thread.sleep(500);
                        completedCount.incrementAndGet();
                        return svc + ":ok";
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return svc + ":interrupted";
                    }
                },
                opts);

        Thread.sleep(3000);

        assertThat(completedCount.get())
                .as("Par.map() fail-fast: not all tasks completed")
                .isLessThan(services.size());

        String report = result.reportString();
        assertThat(report).as("Report should show the FAILED task (payment)").contains("FAILED:1");
        assertThat(report).as("Report should show tasks cancelled by fail-fast").contains("CANCELLED:");
        // reportString 按终止归类，兄弟任务的 fail-fast 归因在各自 termination 的取消原因里
        long failFastSiblings = result.results().stream()
                .filter(r -> r.termination().kind() == TaskTermination.Kind.CANCELLED)
                .filter(r ->
                        r.termination().cancellationReason().kind() == CancellationReason.Kind.ABORTED_BY_FAIL_FAST)
                .count();
        assertThat(failFastSiblings).as("siblings aborted by fail-fast").isEqualTo(9);
    }
}

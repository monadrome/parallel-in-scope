package demo.article;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.monadrome.parallelinscope.BatchOptions;
import io.github.monadrome.parallelinscope.CancellationReason;
import io.github.monadrome.parallelinscope.Par;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.TaskBatchResult;
import io.github.monadrome.parallelinscope.TaskTermination;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** 用模拟的 HTTP、数据库和缓存调用演示快速失败与分片汇总。 */
public class BatchBestPracticesTest {

    private ExecutorService pool;
    private Par par;

    @BeforeEach
    void setUp() {
        pool = Executors.newFixedThreadPool(8);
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
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void scenario1_batchHttpCalls() throws Exception {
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

        BatchOptions opts = BatchOptions.timeout("batch-http", java.time.Duration.ofMillis(3000))
                .parallelism(5);

        AtomicInteger completedCount = new AtomicInteger(0);

        TaskBatchResult<String> result = par.map(
                services,
                svc -> {
                    if ("payment".equals(svc)) {
                        throw new RuntimeException("payment service unavailable");
                    }
                    try {
                        Thread.sleep(500);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return svc + ":interrupted";
                    }
                    completedCount.incrementAndGet();
                    return svc + ":ok";
                },
                opts);

        Thread.sleep(3500);

        assertThat(completedCount.get()).as("fail-fast 应取消部分任务，不是全部完成").isLessThan(services.size());

        String report = result.reportString();
        assertThat(report).as("report 应包含 payment 的 FAILED 状态").contains("FAILED:1");
        assertThat(report).as("report 应包含被 fail-fast 取消的任务").contains("CANCELLED:");
        // reportString 按终止归类，兄弟任务的 fail-fast 归因在各自 termination 的取消原因里
        long failFastSiblings = result.results().stream()
                .filter(r -> r.termination().kind() == TaskTermination.Kind.CANCELLED)
                .filter(r ->
                        r.termination().cancellationReason().kind() == CancellationReason.Kind.ABORTED_BY_FAIL_FAST)
                .count();
        assertThat(failFastSiblings).as("siblings aborted by fail-fast").isEqualTo(9);
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void scenario2_dbShardQuery() throws Exception {
        int totalIds = 10000;
        int shardSize = 1000;
        int parallelism = 3;

        List<Long> allIds =
                IntStream.rangeClosed(1, totalIds).mapToObj(Long::valueOf).collect(Collectors.toList());

        List<List<Long>> shards = new ArrayList<>();
        for (int i = 0; i < allIds.size(); i += shardSize) {
            shards.add(new ArrayList<>(allIds.subList(i, Math.min(i + shardSize, allIds.size()))));
        }
        assertThat(shards).hasSize(10);

        BatchOptions opts = BatchOptions.timeout("db-batch-query", java.time.Duration.ofMillis(30000))
                .parallelism(parallelism);

        long start = System.currentTimeMillis();

        TaskBatchResult<List<Long>> result = par.map(
                shards,
                shard -> {
                    try {
                        Thread.sleep(50);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    return shard;
                },
                opts);

        List<Long> queriedIds = new ArrayList<>();
        for (int i = 0;
                i
                        < result.results().stream()
                                .map(io.github.monadrome.parallelinscope.ImmediateResult::asFuture)
                                .collect(java.util.stream.Collectors.toList())
                                .size();
                i++) {
            queriedIds.addAll(result.results().stream()
                    .map(io.github.monadrome.parallelinscope.ImmediateResult::asFuture)
                    .collect(java.util.stream.Collectors.toList())
                    .get(i)
                    .get(30, TimeUnit.SECONDS));
        }

        long elapsed = System.currentTimeMillis() - start;

        assertThat(queriedIds).hasSize(totalIds);

        // 十个分片的串行休眠总计 500 毫秒，三个并发名额可分四轮执行。
        assertThat(elapsed).as("并行分片查询 (%dms) 应快于串行 500ms", elapsed).isLessThan(500);

        String report = result.reportString();
        assertThat(report).as("所有分片查询应全部成功").contains("SUCCESS:" + shards.size());
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void scenario3_mixedIoCalls() throws Exception {
        List<String> tasks = Arrays.asList("db-1", "cache-1", "http-1", "db-2", "cache-2");

        BatchOptions opts = BatchOptions.timeout("mixed-io", java.time.Duration.ofMillis(5000))
                .parallelism(3);

        AtomicInteger completedCount = new AtomicInteger(0);

        TaskBatchResult<String> result = par.map(
                tasks,
                task -> {
                    if (task.startsWith("http")) {
                        throw new RuntimeException("HTTP 503 Service Unavailable");
                    }
                    try {
                        Thread.sleep(800);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return task + ":interrupted";
                    }
                    completedCount.incrementAndGet();
                    return task + ":ok";
                },
                opts);

        Thread.sleep(3000);

        assertThat(completedCount.get()).as("fail-fast 应取消部分任务").isLessThan(tasks.size());

        String report = result.reportString();
        assertThat(report).as("report 应包含 HTTP 调用的 FAILED 状态").contains("FAILED:1");
        assertThat(report).as("report 应包含被取消的任务").contains("CANCELLED:");
        long failFastSiblings = result.results().stream()
                .filter(r -> r.termination().kind() == TaskTermination.Kind.CANCELLED)
                .filter(r ->
                        r.termination().cancellationReason().kind() == CancellationReason.Kind.ABORTED_BY_FAIL_FAST)
                .count();
        assertThat(failFastSiblings).as("siblings aborted by fail-fast").isEqualTo(4);
    }
}

package demo.article;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.monadrome.parallelinscope.BatchOptions;
import io.github.monadrome.parallelinscope.Par;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.TaskBatchResult;
import java.util.ArrayList;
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

/** 应用负责分片与合并，批次窗口限制同时在途的模拟查询。 */
class G6_BatchDbQueryTest {

    private static final int TOTAL_IDS = 10000;
    private static final int SHARD_SIZE = 1000;
    private static final int SHARD_COUNT = TOTAL_IDS / SHARD_SIZE;
    private static final long SIMULATED_QUERY_MS = 50;

    private ExecutorService pool;
    private Par par;

    @BeforeEach
    void setUp() {
        pool = Executors.newFixedThreadPool(8);
        ParRuntime config = ParRuntime.builder()
                .register(ParId.of("db-pool"), pool)
                .defaultPar(ParId.of("db-pool"))
                .build();
        par = config.defaultPar();
    }

    @AfterEach
    void tearDown() {
        pool.shutdownNow();
    }

    private List<User> simulateDbQuery(List<Long> ids) {
        try {
            Thread.sleep(SIMULATED_QUERY_MS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return ids.stream().map(id -> new User(id, "user_" + id)).collect(Collectors.toList());
    }

    private <T> List<List<T>> partition(List<T> list, int size) {
        List<List<T>> partitions = new ArrayList<>();
        for (int i = 0; i < list.size(); i += size) {
            partitions.add(new ArrayList<>(list.subList(i, Math.min(i + size, list.size()))));
        }
        return partitions;
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void problem_sequentialShardQuery() {
        List<Long> allIds =
                IntStream.rangeClosed(1, TOTAL_IDS).mapToObj(Long::valueOf).collect(Collectors.toList());

        List<List<Long>> shards = partition(allIds, SHARD_SIZE);
        assertThat(shards).hasSize(SHARD_COUNT);

        long start = System.currentTimeMillis();

        List<User> allUsers = new ArrayList<>();
        for (List<Long> shard : shards) {
            allUsers.addAll(simulateDbQuery(shard));
        }

        long elapsed = System.currentTimeMillis() - start;

        assertThat(allUsers).hasSize(TOTAL_IDS);

        assertThat(elapsed)
                .as("串行分片查询耗时应 >= %dms（10 片 * %dms/片）", SHARD_COUNT * SIMULATED_QUERY_MS, SIMULATED_QUERY_MS)
                .isGreaterThanOrEqualTo(SHARD_COUNT * SIMULATED_QUERY_MS);
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void solution_parMapParallelShardQuery() throws Exception {
        int parallelism = 5;

        List<Long> allIds =
                IntStream.rangeClosed(1, TOTAL_IDS).mapToObj(Long::valueOf).collect(Collectors.toList());

        List<List<Long>> shards = partition(allIds, SHARD_SIZE);
        assertThat(shards).hasSize(SHARD_COUNT);

        BatchOptions options = BatchOptions.timeout("db-batch-query", java.time.Duration.ofMillis(30000))
                .parallelism(parallelism);

        long start = System.currentTimeMillis();

        TaskBatchResult<List<User>> result = par.map(
                shards,
                shard -> {
                    return simulateDbQuery(shard);
                },
                options);

        List<User> allUsers = new ArrayList<>();
        for (int i = 0;
                i
                        < result.results().stream()
                                .map(io.github.monadrome.parallelinscope.ImmediateResult::asFuture)
                                .collect(java.util.stream.Collectors.toList())
                                .size();
                i++) {
            allUsers.addAll(result.results().stream()
                    .map(io.github.monadrome.parallelinscope.ImmediateResult::asFuture)
                    .collect(java.util.stream.Collectors.toList())
                    .get(i)
                    .get(30, TimeUnit.SECONDS));
        }

        long elapsed = System.currentTimeMillis() - start;

        assertThat(allUsers).hasSize(TOTAL_IDS);

        // 十片分两轮查询，理想耗时约 100 毫秒，断言为调度留出余量。
        long sequentialTime = SHARD_COUNT * SIMULATED_QUERY_MS;
        assertThat(elapsed)
                .as("并行分片查询耗时 (%dms) 应明显低于串行耗时 (%dms)", elapsed, sequentialTime)
                .isLessThan(sequentialTime);

        String report = result.reportString();
        assertThat(report).as("所有分片查询应全部成功").contains("SUCCESS");
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void solution_concurrencyControlled() throws Exception {
        int parallelism = 3;

        List<Long> allIds =
                IntStream.rangeClosed(1, TOTAL_IDS).mapToObj(Long::valueOf).collect(Collectors.toList());

        List<List<Long>> shards = partition(allIds, SHARD_SIZE);

        AtomicInteger concurrency = new AtomicInteger(0);
        AtomicInteger maxConcurrency = new AtomicInteger(0);

        BatchOptions options = BatchOptions.timeout("db-batch-query", java.time.Duration.ofMillis(30000))
                .parallelism(parallelism);

        TaskBatchResult<List<User>> result = par.map(
                shards,
                shard -> {
                    int cur = concurrency.incrementAndGet();
                    maxConcurrency.updateAndGet(prev -> Math.max(prev, cur));
                    try {
                        return simulateDbQuery(shard);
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
                .as("并发峰值 (%d) 应受 parallelism (%d) 控制", maxConcurrency.get(), parallelism)
                .isLessThanOrEqualTo(parallelism + 1);
    }

    static class User {
        final long id;
        final String name;

        User(long id, String name) {
            this.id = id;
            this.name = name;
        }

        @Override
        public String toString() {
            return "User{id=" + id + ", name='" + name + "'}";
        }
    }
}

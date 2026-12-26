package demo.article;

import static org.assertj.core.api.Assertions.assertThat;

import com.google.common.util.concurrent.Futures;
import io.github.monadrome.parallelinscope.BatchOptions;
import io.github.monadrome.parallelinscope.Par;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.TaskBatchResult;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** 批次选项承载超时和并行度，映射函数只接收业务参数。 */
public class B2_FunctionSignatureBloatTest {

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

    private static String fetchWithBloat(String url, String traceId, long timeoutMs, boolean[] cancelFlag) {
        if (cancelFlag[0]) {
            return "CANCELLED";
        }
        String oldTrace = Thread.currentThread().getName();
        try {
            return "fetched-" + url + "-trace-" + traceId;
        } finally {
            // 实际写入 MDC 时要在这里恢复原值。
        }
    }

    private static List<String> batchFetchWithBloat(
            List<String> urls,
            String traceId,
            String userId,
            String orgId,
            long timeoutMs,
            boolean[] cancelFlag,
            int retryCount) {
        List<String> results = new ArrayList<>();
        for (String url : urls) {
            if (cancelFlag[0]) break;
            for (int retry = 0; retry <= retryCount; retry++) {
                try {
                    results.add("fetched-" + url + "-org-" + orgId + "-user-" + userId);
                    break;
                } catch (Exception e) {
                    if (retry == retryCount) throw new RuntimeException(e);
                }
            }
        }
        return results;
    }

    @Test
    void bloatedSignature_requiresPlumbingParameters() {
        String traceId = "trace-abc-123";
        long timeoutMs = 5000;
        boolean[] cancelFlag = new boolean[] {false};

        String result1 = fetchWithBloat("http://api.example.com/users", traceId, timeoutMs, cancelFlag);
        assertThat(result1).contains("fetched-");
        assertThat(result1).contains("trace-trace-abc-123");

        List<String> urls = Arrays.asList("url1", "url2", "url3");
        List<String> results = batchFetchWithBloat(urls, traceId, "user-1", "org-1", timeoutMs, cancelFlag, 3);
        assertThat(results).hasSize(3);
        assertThat(results.get(0)).contains("org-org-1");
    }

    @Test
    void parMap_cleanSignature_onlyBusinessParam() throws Exception {
        BatchOptions opts = BatchOptions.timeout("fetch-data", java.time.Duration.ofMillis(5000))
                .parallelism(3);

        List<String> urls = Arrays.asList(
                "http://api.example.com/users", "http://api.example.com/orders", "http://api.example.com/products");

        TaskBatchResult<String> result = par.batch(opts)
                .map(urls, url -> {
                    return "fetched-" + url;
                })
                .runAll();

        // runAll() 返回的结果已经冻结，这里演示用 Guava 读取结果。
        Futures.allAsList(result.results().stream()
                        .map(io.github.monadrome.parallelinscope.ImmediateResult::asFuture)
                        .collect(java.util.stream.Collectors.toList()))
                .get();

        String report = result.reportString();
        assertThat(report).startsWith("SUCCESS:3");
    }

    @Test
    void parMap_multipleContextParams_allHandledImplicitly() {
        AtomicInteger processedCount = new AtomicInteger(0);

        BatchOptions opts = BatchOptions.timeout("complex-task", java.time.Duration.ofMillis(3000))
                .parallelism(2);

        List<Integer> orderIds = Arrays.asList(101, 102, 103, 104);

        TaskBatchResult<String> result = par.batch(opts)
                .map(orderIds, orderId -> {
                    processedCount.incrementAndGet();
                    return "order-" + orderId + "-processed";
                })
                .runAll();

        try {
            Thread.sleep(2000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }

        assertThat(processedCount.get()).isEqualTo(4);

        String report = result.reportString();
        assertThat(report).startsWith("SUCCESS:4");
    }
}

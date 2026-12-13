package demo.article;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.monadrome.parallelinscope.BatchOptions;
import io.github.monadrome.parallelinscope.Checkpoints;
import io.github.monadrome.parallelinscope.Par;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.TaskBatchResult;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

public class A1_CancelTrueInvalidTest {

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
    void cancelTrue_doesNotStopNonInterruptibleTask() throws Exception {
        final CountDownLatch started = new CountDownLatch(3);
        AtomicInteger completed = new AtomicInteger(0);
        List<Future<?>> futures = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            futures.add(pool.submit(() -> {
                started.countDown();
                long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
                while (System.nanoTime() < end) {
                    /* 忙等待，不检查 Thread.interrupted() */
                }
                completed.incrementAndGet();
            }));
        }
        started.await(3, TimeUnit.SECONDS);
        futures.forEach(f -> f.cancel(true));
        // 取消成功后 get 会抛出 CancellationException。循环是否退出要另看 completed。
        for (Future<?> f : futures) {
            try {
                f.get(5, TimeUnit.SECONDS);
            } catch (Exception ignored) {
            }
        }
        Thread.sleep(3000);
        assertThat(completed.get()).isEqualTo(3);
    }

    @Test
    void parMap_withTimeout_cancelsTasks() throws Exception {
        BatchOptions opts = BatchOptions.timeout("cancel-demo", java.time.Duration.ofMillis(500))
                .parallelism(3);

        List<Integer> input = Arrays.asList(1, 2, 3);
        long start = System.currentTimeMillis();
        TaskBatchResult<Integer> result = par.map(
                input,
                x -> {
                    Checkpoints.checkSleep(5000, TimeUnit.MILLISECONDS);
                    return x;
                },
                opts);

        Thread.sleep(2000);
        long elapsed = System.currentTimeMillis() - start;
        assertThat(elapsed).isLessThan(5000);
    }
}

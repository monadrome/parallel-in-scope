package demo.article;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.monadrome.parallelinscope.BatchOptions;
import io.github.monadrome.parallelinscope.Par;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.TaskBatchResult;
import io.github.monadrome.parallelinscope.TaskExitObservation;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

public class G1_CompletionFutureMonitoringTest {

    private ExecutorService pool;
    private ExecutorService callbackExecutor;

    @BeforeEach
    void setUp() {
        pool = Executors.newFixedThreadPool(4);
        callbackExecutor = Executors.newSingleThreadExecutor();
    }

    @AfterEach
    void tearDown() {
        pool.shutdownNow();
        callbackExecutor.shutdownNow();
    }

    @Test
    void vanillaExecutorService_hasNoMonitoringHook() throws Exception {
        List<Long> manualTimings = Collections.synchronizedList(new ArrayList<>());
        AtomicInteger failureCount = new AtomicInteger(0);

        List<String> inputs = Arrays.asList("a", "b", "c", "d", "e");
        List<java.util.concurrent.Future<String>> futures = new ArrayList<>();

        for (String input : inputs) {
            futures.add(pool.submit(() -> {
                long start = System.nanoTime(); // 从任务内部开始计时，测不到此前的排队时间。
                try {
                    Thread.sleep(50);
                    return input.toUpperCase();
                } catch (Exception e) {
                    failureCount.incrementAndGet();
                    throw e;
                } finally {
                    manualTimings.add(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start));
                }
            }));
        }

        for (java.util.concurrent.Future<String> f : futures) {
            f.get(5, TimeUnit.SECONDS);
        }

        assertThat(manualTimings).hasSize(5);
        for (Long timing : manualTimings) {
            assertThat(timing).isGreaterThanOrEqualTo(40);
        }
        assertThat(failureCount.get()).isEqualTo(0);
    }

    @Test
    void parMap_withFinalObservations_capturesSuccessfulTaskSnapshots() throws Exception {
        List<TaskExitObservation<String>> snapshots = Collections.synchronizedList(new ArrayList<>());
        java.util.concurrent.CountDownLatch callbackDone = new java.util.concurrent.CountDownLatch(1);

        ParRuntime config = ParRuntime.builder()
                .register(ParId.of("test-pool"), pool)
                .defaultPar(ParId.of("test-pool"))
                .build();
        Par par = config.defaultPar();

        List<Integer> input = Arrays.asList(1, 2, 3, 4, 5);
        BatchOptions opts = BatchOptions.timeout("monitor-demo", java.time.Duration.ofMillis(5000))
                .parallelism(5);

        TaskBatchResult<String> result = par.batch(opts)
                .map(input, x -> {
                    long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(50);
                    while (System.nanoTime() < deadline) {
                        /* busy wait */
                    }
                    return "result-" + x;
                })
                .runAll();

        // runAll() 已同步返回；观测是冻结数据，监控 executor 的生命周期归应用。
        List<TaskExitObservation<String>> completions = result.completions();
        callbackExecutor.execute(() -> {
            snapshots.addAll(completions);
            callbackDone.countDown();
        });
        assertThat(callbackDone.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(snapshots).hasSize(5);

        assertThat(completions).hasSize(5);
        assertThat(completions).extracting(TaskExitObservation::taskIndex).containsExactly(0, 1, 2, 3, 4);

        for (TaskExitObservation<String> event : completions) {
            assertThat(event.taskName()).isEqualTo("monitor-demo");
        }

        // 50 毫秒的忙循环为耗时断言留出余量。
        for (TaskExitObservation<String> event : completions) {
            assertThat(event.executionTime().toMillis())
                    .as("Task %s execution time", event.taskName())
                    .isGreaterThanOrEqualTo(40);
        }

        for (TaskExitObservation<String> event : completions) {
            assertThat(event.totalTime().toNanos())
                    .as("Task %s total time >= execution time", event.taskName())
                    .isGreaterThanOrEqualTo(event.executionTime().toNanos());
        }

        for (TaskExitObservation<String> event : completions) {
            assertThat(event.failure())
                    .as("Task %s should not have exception", event.taskName())
                    .isNull();
        }

        String report = result.reportString();
        assertThat(report).contains("SUCCESS:5");
        config.close();
    }

    @Test
    void parMap_withFinalObservations_capturesFailedTaskException() throws Exception {
        ParRuntime config = ParRuntime.builder()
                .register(ParId.of("test-pool"), pool)
                .defaultPar(ParId.of("test-pool"))
                .build();
        Par par = config.defaultPar();

        // 窗口只放行一项，确保第二项失败前第一项已经完成。
        List<Integer> input = Arrays.asList(1, 2);
        BatchOptions opts = BatchOptions.timeout("fail-demo", java.time.Duration.ofMillis(5000))
                .parallelism(1);

        TaskBatchResult<String> result = par.batch(opts)
                .map(input, x -> {
                    long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(50);
                    while (System.nanoTime() < deadline) {
                        /* busy wait */
                    }
                    if (x == 2) {
                        throw new RuntimeException("item " + x + " failed");
                    }
                    return "result-" + x;
                })
                .runAll();

        List<TaskExitObservation<String>> completions = result.completions();
        assertThat(completions).hasSize(2);

        TaskExitObservation<String> failedEvent = completions.stream()
                .filter(e -> e.termination().kind() == io.github.monadrome.parallelinscope.TaskTermination.Kind.FAILED)
                .findFirst()
                .orElseThrow(() -> new AssertionError("No failed event found"));
        assertThat(failedEvent.failure().getMessage()).contains("item 2 failed");

        assertThat(failedEvent.taskName()).isEqualTo("fail-demo");

        long successCount = completions.stream()
                .filter(e -> e.termination().kind() == io.github.monadrome.parallelinscope.TaskTermination.Kind.SUCCESS)
                .count();
        assertThat(successCount).isEqualTo(1);

        String report = result.reportString();
        assertThat(report).contains("SUCCESS:1");
        assertThat(report).contains("FAILED:1");
        config.close();
    }
}

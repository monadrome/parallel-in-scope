package demo.article;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.monadrome.parallelinscope.BatchOptions;
import io.github.monadrome.parallelinscope.CancellationReason;
import io.github.monadrome.parallelinscope.Checkpoints;
import io.github.monadrome.parallelinscope.Par;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.TaskBatchResult;
import io.github.monadrome.parallelinscope.TaskTermination;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

public class G3_CheckpointsCooperativeCancelTest {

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
    void problem_cpuIntensiveLoopIgnoresInterrupt() throws Exception {
        final int taskCount = 4;
        final long loopDurationSec = 2;
        CountDownLatch started = new CountDownLatch(taskCount);
        AtomicInteger completed = new AtomicInteger(0);
        List<Future<?>> futures = new ArrayList<>();

        for (int i = 0; i < taskCount; i++) {
            futures.add(pool.submit(() -> {
                started.countDown();
                long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(loopDurationSec);
                while (System.nanoTime() < end) {
                    /* 忙等待：紧密循环不检查 Thread.interrupted() */
                }
                completed.incrementAndGet();
            }));
        }

        started.await(3, TimeUnit.SECONDS);

        futures.forEach(f -> f.cancel(true));

        long start = System.currentTimeMillis();

        for (Future<?> f : futures) {
            try {
                f.get(5, TimeUnit.SECONDS);
            } catch (Exception ignored) {
                // future 取消后，循环是否跑完要另看 completed。
            }
        }

        Thread.sleep(loopDurationSec * 1000 + 500);
        long elapsed = System.currentTimeMillis() - start;

        assertThat(completed.get())
                .as("CPU 密集任务忽略 interrupt，cancel(true) 无效，所有任务仍然完成")
                .isEqualTo(taskCount);

        assertThat(elapsed)
                .as("任务耗时约 %d 秒——中断没有提前终止循环", loopDurationSec)
                .isGreaterThanOrEqualTo(loopDurationSec * 1000 - 200);
    }

    /** Thread.sleep 可被中断。实际 I/O 能否中止取决于客户端。 */
    @Test
    void solution_parMapTimeoutCancelsIoTasks() throws Exception {
        BatchOptions opts = BatchOptions.timeout("io-task", java.time.Duration.ofMillis(500))
                .parallelism(4);

        List<Integer> input = Arrays.asList(1, 2, 3, 4);
        long start = System.currentTimeMillis();

        TaskBatchResult<String> result = par.map(
                input,
                x -> {
                    try {
                        Thread.sleep(5000);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new RuntimeException("Task interrupted", e);
                    }
                    return "result-" + x;
                },
                opts);

        Thread.sleep(2000);
        long elapsed = System.currentTimeMillis() - start;

        assertThat(elapsed).as("Par.map() 超时取消生效，耗时远小于 20 秒").isLessThan(5000);

        boolean anyFailedOrCancelled = false;
        for (int i = 0;
                i
                        < result.results().stream()
                                .map(io.github.monadrome.parallelinscope.ImmediateResult::asFuture)
                                .collect(java.util.stream.Collectors.toList())
                                .size();
                i++) {
            Future<String> future = result.results().stream()
                    .map(io.github.monadrome.parallelinscope.ImmediateResult::asFuture)
                    .collect(java.util.stream.Collectors.toList())
                    .get(i);
            if (future.isDone()) {
                if (future.isCancelled()) {
                    anyFailedOrCancelled = true;
                } else {
                    try {
                        future.get(1, TimeUnit.SECONDS);
                    } catch (ExecutionException e) {
                        // InterruptedException wrapped in RuntimeException
                        anyFailedOrCancelled = true;
                        assertThat(e.getCause()).as("任务因中断而抛出异常").isInstanceOf(RuntimeException.class);
                    }
                }
            }
        }
        assertThat(anyFailedOrCancelled).as("至少有一个任务因超时取消而失败").isTrue();

        // reportString() 按终止归类，deadline 的精确归因在每个元素 termination 的取消原因里
        String report = result.reportString();
        assertThat(report).as("报告中应包含取消状态").contains("CANCELLED");
        for (io.github.monadrome.parallelinscope.ImmediateResult<String> element : result.results()) {
            assertThat(element.termination().kind()).isEqualTo(TaskTermination.Kind.CANCELLED);
            assertThat(element.termination().cancellationReason().kind())
                    .as("deadline 取消被精确归因")
                    .isEqualTo(CancellationReason.Kind.DEADLINE_EXCEEDED);
        }
    }

    /** 检查点读到取消时抛出 LeanCancellationException，让计算循环退出。 */
    @Test
    void solution_checkpointsCancelCpuIntensiveLoop() throws Exception {
        BatchOptions opts = BatchOptions.timeout("cpu-checkpoint", java.time.Duration.ofMillis(500))
                .parallelism(4);

        List<Integer> input = Arrays.asList(1, 2, 3, 4);
        long start = System.currentTimeMillis();

        TaskBatchResult<Integer> result = par.map(
                input,
                x -> {
                    int iterations = 0;
                    long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                    while (System.nanoTime() < end) {
                        iterations++;
                        if (iterations % 10000 == 0) {
                            Checkpoints.checkpoint();
                        }
                    }
                    return iterations;
                },
                opts);

        Thread.sleep(2000);
        long elapsed = System.currentTimeMillis() - start;

        assertThat(elapsed)
                .as("Checkpoints.checkpoint(...) 在 500ms 超时后立即停止 CPU 循环")
                .isLessThan(5000);

        String report = result.reportString();
        assertThat(report).as("报告中应包含取消状态").contains("CANCELLED");
        for (io.github.monadrome.parallelinscope.ImmediateResult<Integer> element : result.results()) {
            assertThat(element.termination().kind()).isEqualTo(TaskTermination.Kind.CANCELLED);
            assertThat(element.termination().cancellationReason().kind())
                    .as("deadline 取消被精确归因")
                    .isEqualTo(CancellationReason.Kind.DEADLINE_EXCEEDED);
        }
    }
}

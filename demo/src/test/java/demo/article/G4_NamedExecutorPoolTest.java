package demo.article;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.monadrome.parallelinscope.BatchOptions;
import io.github.monadrome.parallelinscope.Par;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.TaskBatchResult;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** 查找未知键会失败。选错已注册的池仍要靠线程名等线索发现。 */
class G4_NamedExecutorPoolTest {

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void problem_wrongPoolPassedSilently_noCompileError() throws Exception {
        ExecutorService ioPool = Executors.newFixedThreadPool(16, new java.util.concurrent.ThreadFactory() {
            private int count = 0;

            @Override
            public Thread newThread(Runnable r) {
                return new Thread(r, "io-pool-thread-" + count++);
            }
        });
        ExecutorService cpuPool = Executors.newFixedThreadPool(4, new java.util.concurrent.ThreadFactory() {
            private int count = 0;

            @Override
            public Thread newThread(Runnable r) {
                return new Thread(r, "cpu-pool-thread-" + count++);
            }
        });

        try {
            List<String> items = Arrays.asList("a", "b", "c", "d", "e");

            // 故意把 I/O 任务交给同类型的 CPU 池。
            List<java.util.concurrent.Future<String>> futures = new java.util.ArrayList<>();
            for (String item : items) {
                futures.add(cpuPool.submit(() -> {
                    return Thread.currentThread().getName() + ":" + item;
                }));
            }

            for (java.util.concurrent.Future<String> f : futures) {
                String result = f.get(5, TimeUnit.SECONDS);
                assertThat(result).as("IO 任务误用了 cpuPool，线程名应包含 'cpu-pool'").contains("cpu-pool");
            }
        } finally {
            ioPool.shutdownNow();
            cpuPool.shutdownNow();
        }
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void solution_namedExecutors_cleanSeparation() throws Exception {
        ExecutorService ioPool = Executors.newFixedThreadPool(8, new java.util.concurrent.ThreadFactory() {
            private int count = 0;

            @Override
            public Thread newThread(Runnable r) {
                return new Thread(r, "io-pool-thread-" + count++);
            }
        });
        ExecutorService cpuPool = Executors.newFixedThreadPool(4, new java.util.concurrent.ThreadFactory() {
            private int count = 0;

            @Override
            public Thread newThread(Runnable r) {
                return new Thread(r, "cpu-pool-thread-" + count++);
            }
        });

        try {
            ParRuntime config = ParRuntime.builder()
                    .register(ParId.of("io-pool"), ioPool)
                    .register(ParId.of("cpu-pool"), cpuPool)
                    .defaultPar(ParId.of("io-pool"))
                    .build();
            Par par = config.par(ParId.of("io-pool"));
            Par cpuPar = config.par(ParId.of("cpu-pool"));

            List<String> items = Arrays.asList("a", "b", "c", "d", "e");

            BatchOptions ioOpts = BatchOptions.timeout("fetch-data", java.time.Duration.ofMillis(5000))
                    .parallelism(4);
            TaskBatchResult<String> ioResult = par.batch(ioOpts)
                    .map(items, item -> {
                        return "io:" + Thread.currentThread().getName() + ":" + item;
                    })
                    .runAll();

            BatchOptions cpuOpts = BatchOptions.timeout("compute", java.time.Duration.ofMillis(5000))
                    .parallelism(4);
            TaskBatchResult<String> cpuResult = cpuPar.batch(cpuOpts)
                    .map(items, item -> {
                        return "cpu:" + Thread.currentThread().getName() + ":" + item;
                    })
                    .runAll();

            for (int i = 0;
                    i
                            < ioResult.results().stream()
                                    .map(io.github.monadrome.parallelinscope.ImmediateResult::asFuture)
                                    .collect(java.util.stream.Collectors.toList())
                                    .size();
                    i++) {
                String result = ioResult.results().stream()
                        .map(io.github.monadrome.parallelinscope.ImmediateResult::asFuture)
                        .collect(java.util.stream.Collectors.toList())
                        .get(i)
                        .get(5, TimeUnit.SECONDS);
                assertThat(result).as("IO 任务应跑在 io-pool 上").contains("io-pool");
            }

            for (int i = 0;
                    i
                            < cpuResult.results().stream()
                                    .map(io.github.monadrome.parallelinscope.ImmediateResult::asFuture)
                                    .collect(java.util.stream.Collectors.toList())
                                    .size();
                    i++) {
                String result = cpuResult.results().stream()
                        .map(io.github.monadrome.parallelinscope.ImmediateResult::asFuture)
                        .collect(java.util.stream.Collectors.toList())
                        .get(i)
                        .get(5, TimeUnit.SECONDS);
                assertThat(result).as("CPU 任务应跑在 cpu-pool 上").contains("cpu-pool");
            }

            assertThat(ioResult.reportString()).contains("SUCCESS:5");
            assertThat(cpuResult.reportString()).contains("SUCCESS:5");

            try {
                config.par(ParId.of("nonexistent-pool"))
                        .batch(ioOpts)
                        .map(items, item -> item)
                        .runAll();
                assertThat(false).as("应抛出 IllegalArgumentException").isTrue();
            } catch (IllegalArgumentException e) {
                assertThat(e.getMessage()).contains("nonexistent-pool");
            }

        } finally {
            ioPool.shutdownNow();
            cpuPool.shutdownNow();
        }
    }
}

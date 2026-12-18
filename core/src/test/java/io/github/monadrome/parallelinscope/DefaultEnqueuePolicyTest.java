package io.github.monadrome.parallelinscope;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/** A buffered pool can accept a full batch without invoking its caller-runs handler. */
class DefaultEnqueuePolicyTest {

    @Test
    void aBufferedPoolRunsTheBatchOnItsWorkers() throws Exception {
        ThreadPoolExecutor pool = new ThreadPoolExecutor(
                2,
                2,
                0,
                TimeUnit.SECONDS,
                new java.util.concurrent.ArrayBlockingQueue<>(100),
                r -> new Thread(r, "worker"),
                new ThreadPoolExecutor.CallerRunsPolicy());
        pool.prestartAllCoreThreads();
        ParRuntime runtime = ParRuntime.builder().register(ParId.of("w"), pool).build();
        List<Integer> inputs = new ArrayList<>();
        for (int i = 0; i < 12; i++) {
            inputs.add(i);
        }
        String callerThread = Thread.currentThread().getName();
        try {
            List<String> threads = runtime.par(ParId.of("w"))
                    .submitBatch(
                            inputs,
                            i -> Thread.currentThread().getName(),
                            BatchOptions.timeout("b", Duration.ofSeconds(30)))
                    .valuesOrThrow();

            assertThat(threads).hasSize(inputs.size());
            assertThat(threads).doesNotContain(callerThread);
            assertThat(threads).allMatch(name -> name.equals("worker"));
        } finally {
            runtime.close();
            pool.shutdownNow();
        }
    }
}

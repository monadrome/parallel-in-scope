package io.github.monadrome.parallelinscope;

import static org.assertj.core.api.Assertions.assertThat;

import com.google.common.collect.ImmutableSet;
import com.google.common.util.concurrent.Uninterruptibles;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;

/** Concurrent first waits on the same pool form a single cycle and announce it once. */
@Isolated
@Tag("C-0003")
class C0003ConcurrentFirstAdmissionsOnceContractTest {

    @Test
    void concurrentFirstAdmissionsStillWarnOnce() throws Exception {
        List<Integer> inputs = List.of(1, 2, 3, 4, 5, 6, 7, 8);
        CountDownLatch ready = new CountDownLatch(inputs.size());
        // Leave a worker free for nested work even when all eight callers are waiting.
        ExecutorService pool = Executors.newFixedThreadPool(inputs.size() + 1);
        ParId id = ParId.of("ct012-entry");
        BlockingQueue<LogRecord> warnings = new LinkedBlockingQueue<>();
        try (WaitCycleWarnings capture = WaitCycleWarnings.listen(warnings::add);
                ParRuntime runtime = ParRuntime.builder().register(id, pool).build()) {
            Par par = runtime.par(id);
            TaskBatchResult<Integer> result = par.map(
                    inputs,
                    value -> {
                        ready.countDown();
                        assertThat(Uninterruptibles.awaitUninterruptibly(ready, 10, TimeUnit.SECONDS))
                                .isTrue();
                        return par.map(List.of(value), item -> item, BatchOptions.inheritTimeout("inner"))
                                .valuesOrThrow()
                                .get(0);
                    },
                    BatchOptions.timeout("outer", Duration.ofSeconds(30)).parallelism(inputs.size()));

            assertThat(result.valuesOrThrow()).containsExactlyElementsOf(inputs);
            assertThat(runtime.executorWaitReport().cyclicComponents())
                    .singleElement()
                    .satisfies(component -> assertThat(component.cycle()).containsExactly(ImmutableSet.of(id)));
            LogRecord first = warnings.poll(10, TimeUnit.SECONDS);
            assertThat(first).isNotNull();
            assertThat(first.getLevel()).isEqualTo(Level.WARNING);
            // Keep listening after all admissions return because warnings are delivered asynchronously.
            assertThat(warnings.poll(1, TimeUnit.SECONDS)).isNull();
        } finally {
            pool.shutdownNow();
        }
    }
}

/** Captures cycle diagnostics on the library's JUL channel for the duration of one isolated test. */
final class WaitCycleWarnings extends Handler implements AutoCloseable {
    // Earlier runtimes may still deliver warnings after their tests return. A thread that
    // predates this runtime cannot be one of its own diagnostic workers.
    private final ImmutableSet<Thread> earlierThreads =
            ImmutableSet.copyOf(Thread.getAllStackTraces().keySet());
    private final Logger logger = Logger.getLogger("io.github.monadrome.parallelinscope");
    private final Consumer<LogRecord> onWarning;

    private WaitCycleWarnings(Consumer<LogRecord> onWarning) {
        this.onWarning = onWarning;
    }

    static WaitCycleWarnings listen(Consumer<LogRecord> onWarning) {
        WaitCycleWarnings handler = new WaitCycleWarnings(onWarning);
        handler.logger.addHandler(handler);
        return handler;
    }

    @Override
    public void publish(LogRecord record) {
        if (record.getLevel() == Level.WARNING && !earlierThreads.contains(Thread.currentThread())) {
            onWarning.accept(record);
        }
    }

    @Override
    public void flush() {}

    @Override
    public void close() {
        logger.removeHandler(this);
    }
}

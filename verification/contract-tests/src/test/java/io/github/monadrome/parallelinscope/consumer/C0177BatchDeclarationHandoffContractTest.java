package io.github.monadrome.parallelinscope.consumer;

import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.common.util.concurrent.ThreadFactoryBuilder;
import io.github.monadrome.parallelinscope.MappedBatch;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.TaskBatchResult;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Tag("C-0177")
class C0177BatchDeclarationHandoffContractTest {
    @Test
    @Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void snapshotsBeforeFirstExecutorHandoff() throws Exception {
        verifySnapshot(false);
    }

    @Test
    @Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void snapshotsIncludeChangesAfterDeclaration() throws Exception {
        verifySnapshot(true);
    }

    private static void verifySnapshot(boolean editBeforeTerminal) throws Exception {
        Object repeated = new Object();
        Object other = new Object();
        Object extra = new Object();
        Object replacement = new Object();
        List<Object> inputs = new ArrayList<>(Arrays.asList(repeated, other, repeated));
        AtomicBoolean handedOff = new AtomicBoolean();
        ExecutorService executor =
                new ThreadPoolExecutor(
                        1,
                        1,
                        0L,
                        MILLISECONDS,
                        new LinkedBlockingQueue<>(),
                        new ThreadFactoryBuilder().setDaemon(true).build()) {
                    @Override
                    public void execute(Runnable command) {
                        if (handedOff.compareAndSet(false, true)) {
                            for (int i = 0; i < inputs.size(); i++) {
                                inputs.set(i, replacement);
                            }
                        }
                        super.execute(command);
                    }
                };
        try (ParRuntime runtime =
                ParRuntime.builder().register(ParId.of("p"), executor).build()) {
            MappedBatch<Object> mapped = runtime.par(ParId.of("p"))
                    .batch("snapshot", Duration.ofSeconds(10))
                    .parallelism(1)
                    .map(inputs, value -> value);
            assertFalse(handedOff.get());
            if (editBeforeTerminal) {
                inputs.add(extra);
            }
            TaskBatchResult<Object> result = mapped.runAll();

            assertTrue(handedOff.get());
            assertTrue(result.termination().successful());
            List<Object> values = result.valuesOrThrow();
            assertEquals(editBeforeTerminal ? 4 : 3, values.size());
            assertSame(repeated, values.get(0));
            assertSame(other, values.get(1));
            assertSame(repeated, values.get(2));
            if (editBeforeTerminal) {
                assertSame(extra, values.get(3));
            }
        } finally {
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(10, SECONDS));
        }
    }
}

package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.monadrome.parallelinscope.BatchCombinedResult;
import io.github.monadrome.parallelinscope.BatchOptions;
import io.github.monadrome.parallelinscope.GroupStep;
import io.github.monadrome.parallelinscope.Par;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.ParRuntimeStats;
import io.github.monadrome.parallelinscope.TaskBatchResult;
import io.github.monadrome.parallelinscope.TaskGroupResult;
import io.github.monadrome.parallelinscope.TaskKey;
import java.time.Duration;
import java.util.Collections;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0103")
class C0103SynchronousScopeTotalsContractTest {
    private static final ParId WORKER = ParId.of("worker");
    private static final Duration SCOPE_TIMEOUT = Duration.ofMinutes(2);
    private static final int WATCHDOG_SECONDS = 30;

    // C001 Preconditions. A timing-enabled runtime uses a caller-owned executor.
    // Observations. Each synchronous normal return adds one scope. Validation,
    // consumed-stage reuse, and subsequent result reads add none.
    // Uncertainties. Reads occur after each call returns, so concurrent read ordering
    // and worker publication order are outside this test.
    @Test
    void recordsEachSynchronousReturnOnce() throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try (ParRuntime runtime = ParRuntime.builder()
                .register(WORKER, executor)
                .defaultPar(WORKER)
                .recordTimings()
                .recordStats("group", "map", "race", "combined", "invalid")
                .build()) {
            Par par = runtime.defaultPar();
            ParRuntimeStats stats = runtime.stats();
            assertTrue(stats.timingsEnabled());
            assertEquals(0L, stats.completedScopes());

            TaskKey<Integer> key = TaskKey.named("member");
            GroupStep stage = runtime.group("group", SCOPE_TIMEOUT).par(key, par, () -> 7);
            TaskGroupResult<Void> group = stage.runAll();
            assertScope(stats.scope("group", ParRuntimeStats.Kind.GROUP), ParRuntimeStats.SizeBucket.ONE);
            assertEquals(1L, stats.completedScopes());

            assertThrows(IllegalStateException.class, stage::runAll);
            assertEquals(1L, stats.completedScopes());

            TaskBatchResult<Integer> batch = par.batch(options("map"))
                    .map(Collections.singletonList(7), value -> value + 1)
                    .runAll();
            assertScope(stats.scope("map", ParRuntimeStats.Kind.BATCH), ParRuntimeStats.SizeBucket.ONE);
            assertEquals(2L, stats.completedScopes());

            assertNotNull(par.batch(options("race"))
                    .map(Collections.singletonList(7), value -> value + 1)
                    .raceK(1));
            assertScope(stats.scope("race", ParRuntimeStats.Kind.RACE), ParRuntimeStats.SizeBucket.ONE);
            assertEquals(3L, stats.completedScopes());

            BatchCombinedResult<Integer, Integer> combined = par.batch(options("combined"))
                    .map(Collections.singletonList(7), value -> value + 1)
                    .combine(par, values -> values.get(0) * 2)
                    .runAll();
            ParRuntimeStats.Counts combinedCounts = stats.scope("combined", ParRuntimeStats.Kind.COMBINED_BATCH);
            assertScope(combinedCounts, ParRuntimeStats.SizeBucket.TWO_TO_FOUR);
            assertEquals(1L, combinedCounts.tasks().successful());
            assertEquals(1L, combinedCounts.combine().successful());
            assertEquals(4L, stats.completedScopes());

            assertThrows(
                    IllegalArgumentException.class,
                    () -> par.batch(options("invalid"))
                            .map(Collections.singletonList(7), value -> value)
                            .raceK(-1));
            ParRuntimeStats.Counts invalid = stats.scope("invalid", ParRuntimeStats.Kind.RACE);
            assertEquals(0L, invalid.confirmed().total() + invalid.unconfirmed().total());
            assertEquals(0L, invalid.timings().scopeDuration().count());
            assertEquals(0L, invalid.timings().cleanupDuration().count());
            assertEquals(4L, stats.completedScopes());

            assertNotNull(group.resultOf(key));
            assertEquals(Collections.singletonList(8), batch.valuesOrThrow());
            assertEquals(Integer.valueOf(16), combined.terminalValueOrThrow());
            assertEquals(4L, stats.completedScopes());
            assertEquals(4L, stats.successfulScopes());
            assertEquals(5L, stats.totalTasks());
            assertEquals(5L, stats.successfulTasks());
        } finally {
            shutdown(executor);
        }
    }

    private static BatchOptions options(String name) {
        return BatchOptions.timeout(name, SCOPE_TIMEOUT);
    }

    private static void assertScope(ParRuntimeStats.Counts counts, ParRuntimeStats.SizeBucket expectedSize) {
        assertEquals(1L, counts.confirmed().total() + counts.unconfirmed().total());
        for (ParRuntimeStats.SizeBucket size : ParRuntimeStats.SizeBucket.values()) {
            assertEquals(size == expectedSize ? 1L : 0L, counts.size(size), size.name());
        }
        assertEquals(1L, counts.timings().scopeDuration().count());
        assertEquals(1L, counts.timings().cleanupDuration().count());
    }

    private static void shutdown(ExecutorService executor) throws InterruptedException {
        executor.shutdownNow();
        assertTrue(executor.awaitTermination(WATCHDOG_SECONDS, TimeUnit.SECONDS));
    }
}

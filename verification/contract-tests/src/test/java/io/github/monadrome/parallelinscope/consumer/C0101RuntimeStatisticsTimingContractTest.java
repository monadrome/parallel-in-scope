package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.*;

import com.google.common.util.concurrent.MoreExecutors;
import io.github.monadrome.parallelinscope.BatchOptions;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.ParRuntimeStats;
import io.github.monadrome.parallelinscope.TaskBatchResult;
import io.github.monadrome.parallelinscope.TaskExitObservation;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.concurrent.ExecutorService;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0101")
class C0101RuntimeStatisticsTimingContractTest {
    private static final Duration TIMEOUT = Duration.ofSeconds(30);

    // CONTRACT-TDD-003; C-0002, C-0004: Run synchronous maps; compare samples to returned observations; durations may
    // be zero.
    @Test
    public void timingsIncludeEmptyScopesAndObservedTasks() {
        ExecutorService executor = MoreExecutors.newDirectExecutorService();
        ParId id = ParId.of("timed-direct");
        ParRuntime runtime = ParRuntime.builder()
                .register(id, executor)
                .defaultPar(id)
                .recordStats("timed")
                .recordTimings()
                .build();
        try {
            TaskBatchResult<Integer> empty = runtime.defaultPar()
                    .batch(BatchOptions.timeout("timed", TIMEOUT))
                    .map(new ArrayList<Integer>(), value -> value)
                    .runAll();
            TaskBatchResult<Integer> result = runtime.defaultPar()
                    .batch(BatchOptions.timeout("timed", TIMEOUT))
                    .map(Arrays.asList(10, 20, 30), value -> value + 1)
                    .runAll();

            assertTrue(empty.executionExitConfirmed());
            assertTrue(result.executionExitConfirmed());
            assertEquals(Arrays.asList(11, 21, 31), result.valuesOrThrow());
            assertEquals(3, result.completions().size());

            double waits = 0;
            double executions = 0;
            for (int i = 0; i < result.completions().size(); i++) {
                TaskExitObservation<Integer> observation = result.completions().get(i);
                assertEquals(i, observation.taskIndex());
                assertTrue(observation.successful());
                assertFalse(observation.waitTime().isNegative());
                assertFalse(observation.executionTime().isNegative());
                waits += observation.waitTime().toNanos();
                executions += observation.executionTime().toNanos();
            }

            ParRuntimeStats.Counts counts = runtime.stats().scope("timed", ParRuntimeStats.Kind.BATCH);
            ParRuntimeStats.Timings timings = counts.timings();
            assertEquals(2, counts.confirmed().successful());
            assertEquals(2, timings.scopeDuration().count());
            assertEquals(2, timings.cleanupDuration().count());
            assertTrue(timings.cleanupDuration().totalNanos() >= 0);
            assertTrue(timings.scopeDuration().totalNanos()
                    >= timings.cleanupDuration().totalNanos());
            assertEquals(3, timings.tasks().waitDuration().count());
            assertEquals(3, timings.tasks().executionDuration().count());
            assertEquals(waits, timings.tasks().waitDuration().totalNanos(), 1.0);
            assertEquals(executions, timings.tasks().executionDuration().totalNanos(), 1.0);
            assertEquals(0, timings.tasks().untimed());
            assertEquals(0, timings.combine().waitDuration().count());
            assertEquals(0, timings.combine().executionDuration().count());
            assertEquals(
                    2,
                    runtime.stats()
                            .scope("timed", ParRuntimeStats.Kind.BATCH)
                            .timings()
                            .scopeDuration()
                            .count());
        } finally {
            runtime.close();
            executor.shutdown();
        }
        assertEquals(
                2,
                runtime.stats()
                        .scope("timed", ParRuntimeStats.Kind.BATCH)
                        .timings()
                        .scopeDuration()
                        .count());
    }
}

package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.*;

import com.google.common.util.concurrent.ListeningExecutorService;
import com.google.common.util.concurrent.MoreExecutors;
import io.github.monadrome.parallelinscope.BatchOptions;
import io.github.monadrome.parallelinscope.Par;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.ParRuntimeStats;
import io.github.monadrome.parallelinscope.TaskBatchResult;
import java.time.Duration;
import java.util.Arrays;
import java.util.Collections;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0102")
class C0102SynchronousMapTimingsContractTest {
    /*
     * CONTRACT-TDD-101
     * Source: C-0101, design/task-group-observability-and-verification
     * sections 10.3–4 and public API Javadocs.
     * Preconditions: timings enabled; one caller-owned direct executor;
     * positive timeout and zero close grace.
     * Sequence: inspect initial timings, return an empty map, return a
     * one-element map, read their values, then close the runtime.
     * Observation window: after each synchronous call returns and after close.
     * Assertions: each result adds exactly one sample to each timer;
     * totals are nonnegative and cumulative; completed direct work is
     * confirmed even with zero grace; reads and close leave timings unchanged.
     * Unobservable: exact clock readings, attribution to individual barriers,
     * freeze/admission ordering, and stability during arbitrary future time
     * cannot be established through these APIs without timing assumptions.
     */
    @Test
    public void synchronousMapsRecordCumulativeTimingsAtZeroGrace() {
        ListeningExecutorService executor = MoreExecutors.newDirectExecutorService();
        ParId id = ParId.of("direct");
        ParRuntime runtime =
                ParRuntime.builder().register(id, executor).recordTimings().build();
        try {
            Par par = runtime.par(id);
            BatchOptions options =
                    BatchOptions.timeout("batch", Duration.ofSeconds(10)).closeGrace(Duration.ZERO);

            assertTrue(runtime.stats().timingsEnabled());
            double[] initial = timings(runtime);
            assertEquals(0.0, initial[0]);
            assertEquals(0.0, initial[1]);
            assertEquals(0.0, initial[2]);
            assertEquals(0.0, initial[3]);

            TaskBatchResult<Integer> empty = par.batch(options)
                    .map(Collections.<Integer>emptyList(), x -> x)
                    .runAll();
            assertTrue(empty.executionExitConfirmed());
            double[] first = timings(runtime);
            assertEquals(1.0, first[0]);
            assertEquals(1.0, first[2]);
            assertTrue(first[1] >= 0.0);
            assertTrue(first[3] >= 0.0);

            TaskBatchResult<Integer> one = par.batch(options)
                    .map(Collections.singletonList(7), x -> x + 1)
                    .runAll();
            assertTrue(one.executionExitConfirmed());
            double[] second = timings(runtime);
            assertEquals(2.0, second[0]);
            assertEquals(2.0, second[2]);
            assertTrue(second[1] >= first[1]);
            assertTrue(second[3] >= first[3]);

            assertEquals(Collections.emptyList(), empty.valuesOrThrow());
            assertEquals(Arrays.asList(8), one.valuesOrThrow());
            assertArrayEquals(second, timings(runtime));

            runtime.close();
            assertArrayEquals(second, timings(runtime));
        } finally {
            runtime.close();
            executor.shutdown();
        }
    }

    private static double[] timings(ParRuntime runtime) {
        ParRuntimeStats.Timings timings =
                runtime.stats().scope("other", ParRuntimeStats.Kind.BATCH).timings();
        return new double[] {
            timings.scopeDuration().count(),
            timings.scopeDuration().totalNanos(),
            timings.cleanupDuration().count(),
            timings.cleanupDuration().totalNanos()
        };
    }
}

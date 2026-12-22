package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.common.util.concurrent.SettableFuture;
import com.google.common.util.concurrent.Uninterruptibles;
import io.github.monadrome.parallelinscope.BatchCombinedResult;
import io.github.monadrome.parallelinscope.BatchOptions;
import io.github.monadrome.parallelinscope.Par;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.ParRuntimeStats;
import io.github.monadrome.parallelinscope.TaskExitObservation;
import io.github.monadrome.parallelinscope.TaskGroupResult;
import io.github.monadrome.parallelinscope.TaskKey;
import java.time.Duration;
import java.util.Collections;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0104")
class C0104FrozenScopeTimingsContractTest {
    private static final ParId WORKER = ParId.of("worker");
    private static final Duration SCOPE_TIMEOUT = Duration.ofMinutes(2);
    private static final int WATCHDOG_SECONDS = 30;

    // C002 Preconditions. Failed inputs skip both kinds of combine. Two started
    // group members stay blocked through cancellation and the shared zero-grace cleanup.
    // Observations. Every declared position contributes an outcome and either a
    // paired timing sample or an untimed count for its role. Cleanup fits inside the
    // caller interval, and late exits leave the frozen result and counters intact.
    // Uncertainties. The watchdog only bounds the test. Public durations expose
    // interval lengths and cannot establish how a positive grace budget was spent.
    @Test
    void countsFrozenPositionsAndKeepsLateExitsOutOfStatistics() throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(2);
        CountDownLatch release = new CountDownLatch(1);
        ParRuntime runtime = ParRuntime.builder()
                .register(WORKER, executor)
                .defaultPar(WORKER)
                .recordStats("group-skip", "batch-skip", "late")
                .recordTimings()
                .build();
        ParRuntimeStats stats = runtime.stats();
        ParRuntimeStats.Counts lateCounts = stats.scope("late", ParRuntimeStats.Kind.GROUP);
        TaskGroupResult<Void> late;
        Map<String, Integer> outstanding;
        Map<String, TaskExitObservation<?>> observations;
        double callerNanos;
        double cleanupNanos;
        double waitNanos;
        double executionNanos;
        try (ParRuntime ignored = runtime) {
            Par par = runtime.defaultPar();

            long groupEntry = System.nanoTime();
            TaskGroupResult<Integer> skippedGroup = runtime.group("group-skip", SCOPE_TIMEOUT)
                    .par(TaskKey.<Integer>named("input"), par, () -> {
                        throw new IllegalStateException("input failed");
                    })
                    .combineValues(TaskKey.<Integer>named("combine"), par, values -> 42)
                    .runAll();
            long groupElapsed = System.nanoTime() - groupEntry;
            ParRuntimeStats.Counts groupCounts = stats.scope("group-skip", ParRuntimeStats.Kind.GROUP);
            assertSkippedCombine(groupCounts, skippedGroup.terminal(), groupElapsed);
            assertTaskTimings(
                    groupCounts.timings().tasks(),
                    1,
                    timedPositions(skippedGroup.members().values()));

            long batchEntry = System.nanoTime();
            BatchCombinedResult<Integer, Integer> skippedBatch = par.mapAndCombine(
                    Collections.singletonList(1),
                    (Integer value) -> {
                        throw new IllegalStateException("input failed");
                    },
                    options("batch-skip"),
                    par,
                    (java.util.List<Integer> values) -> 42);
            long batchElapsed = System.nanoTime() - batchEntry;
            ParRuntimeStats.Counts batchCounts = stats.scope("batch-skip", ParRuntimeStats.Kind.COMBINED_BATCH);
            assertSkippedCombine(batchCounts, skippedBatch.terminal(), batchElapsed);
            assertTaskTimings(
                    batchCounts.timings().tasks(),
                    1,
                    timedPositions(skippedBatch.batchResult().completions()));

            CountDownLatch started = new CountDownLatch(2);
            SettableFuture<Void> cancel = SettableFuture.create();
            FutureTask<TaskGroupResult<Void>> call = new FutureTask<>(() -> runtime.group("late", SCOPE_TIMEOUT)
                    .closeGrace(Duration.ZERO)
                    .cancelOn(cancel)
                    .par(TaskKey.named("first"), par, () -> waitForRelease(started, release))
                    .par(TaskKey.named("second"), par, () -> waitForRelease(started, release))
                    .runAll());
            Thread caller = new Thread(call, "scope-metrics-test-caller");
            caller.setDaemon(true);
            long lateEntry = System.nanoTime();
            caller.start();
            try {
                assertTrue(started.await(WATCHDOG_SECONDS, TimeUnit.SECONDS));
                assertTrue(cancel.set(null));
                late = call.get(WATCHDOG_SECONDS, TimeUnit.SECONDS);
                assertIntervals(lateCounts.timings(), System.nanoTime() - lateEntry);
                outstanding = late.unexitedExecutions();
                observations = late.members();
                assertLateScope(late, lateCounts);
                assertEquals(3L, stats.completedScopes());
                assertEquals(6L, stats.totalTasks());

                ParRuntimeStats.Timings timings = lateCounts.timings();
                callerNanos = timings.scopeDuration().totalNanos();
                cleanupNanos = timings.cleanupDuration().totalNanos();
                waitNanos = timings.tasks().waitDuration().totalNanos();
                executionNanos = timings.tasks().executionDuration().totalNanos();
            } finally {
                release.countDown();
            }
        } finally {
            shutdown(executor);
        }

        assertEquals(outstanding, late.unexitedExecutions());
        assertEquals(observations, late.members());
        assertLateScope(late, lateCounts);
        assertEquals(3L, stats.completedScopes());
        assertEquals(6L, stats.totalTasks());
        ParRuntimeStats.Timings timings = lateCounts.timings();
        assertEquals(callerNanos, timings.scopeDuration().totalNanos(), 0.0);
        assertEquals(cleanupNanos, timings.cleanupDuration().totalNanos(), 0.0);
        assertEquals(waitNanos, timings.tasks().waitDuration().totalNanos(), 0.0);
        assertEquals(executionNanos, timings.tasks().executionDuration().totalNanos(), 0.0);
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

    private static void assertSkippedCombine(
            ParRuntimeStats.Counts counts, TaskExitObservation<?> terminal, long enclosingNanos) {
        assertScope(counts, ParRuntimeStats.SizeBucket.TWO_TO_FOUR);
        assertEquals(1L, counts.tasks().total());
        assertEquals(1L, counts.tasks().failed());
        assertEquals(1L, counts.combine().total());
        assertEquals(0L, counts.combine().successful());
        assertFalse(hasTiming(terminal));
        assertTaskTimings(counts.timings().combine(), 1, 0);
        assertIntervals(counts.timings(), enclosingNanos);
    }

    private static void assertLateScope(TaskGroupResult<Void> result, ParRuntimeStats.Counts counts) {
        assertScope(counts, ParRuntimeStats.SizeBucket.TWO_TO_FOUR);
        assertFalse(result.executionExitConfirmed());
        int outstanding = 0;
        for (int executions : result.unexitedExecutions().values()) {
            outstanding += executions;
        }
        assertEquals(2, outstanding);
        assertEquals(0L, counts.confirmed().total());
        assertEquals(1L, counts.unconfirmed().total());
        assertEquals(2L, counts.unconfirmedExits());
        assertEquals(2L, counts.tasks().total());
        assertEquals(2L, counts.tasks().cancelled());
        assertEquals(0L, counts.combine().total());
        assertEquals(0, timedPositions(result.members().values()));
        assertTaskTimings(counts.timings().tasks(), 2, 0);
        assertTaskTimings(counts.timings().combine(), 0, 0);
    }

    private static void assertIntervals(ParRuntimeStats.Timings timings, long enclosingNanos) {
        double caller = timings.scopeDuration().totalNanos();
        double cleanup = timings.cleanupDuration().totalNanos();
        assertTrue(cleanup >= 0.0);
        assertTrue(cleanup <= caller);
        assertTrue(caller <= enclosingNanos);
    }

    private static void assertTaskTimings(ParRuntimeStats.TaskTimings timings, int declared, int timed) {
        assertEquals(timed, timings.waitDuration().count());
        assertEquals(timed, timings.executionDuration().count());
        assertEquals(declared - timed, timings.untimed());
    }

    private static int timedPositions(Iterable<? extends TaskExitObservation<?>> observations) {
        int timed = 0;
        for (TaskExitObservation<?> observation : observations) {
            if (hasTiming(observation)) {
                timed++;
            }
        }
        return timed;
    }

    private static boolean hasTiming(TaskExitObservation<?> observation) {
        return observation != null && (observation.startTimeNanos() != 0L || observation.endTimeNanos() != 0L);
    }

    private static int waitForRelease(CountDownLatch started, CountDownLatch release) {
        started.countDown();
        Uninterruptibles.awaitUninterruptibly(release);
        return 1;
    }

    private static void shutdown(ExecutorService executor) throws InterruptedException {
        executor.shutdownNow();
        assertTrue(executor.awaitTermination(WATCHDOG_SECONDS, TimeUnit.SECONDS));
    }
}

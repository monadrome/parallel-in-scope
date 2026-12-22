package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.google.common.util.concurrent.MoreExecutors;
import io.github.monadrome.parallelinscope.BatchCombinedResult;
import io.github.monadrome.parallelinscope.BatchOptions;
import io.github.monadrome.parallelinscope.CancellationReason;
import io.github.monadrome.parallelinscope.FailureCause;
import io.github.monadrome.parallelinscope.JoinPolicy;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.ParRuntimeStats;
import io.github.monadrome.parallelinscope.TaskExitObservation;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0105")
class C0105RejectedElementAndSkippedCombineTimingContractTest {
    @Test
    void classifiesEachUntimedPositionFromItsFrozenObservation() {
        String name = "rejected-element";
        ParId elements = ParId.of("elements");
        ParId combine = ParId.of("combine");
        ExecutorService rejecting = Executors.newSingleThreadExecutor();
        ExecutorService inline = MoreExecutors.newDirectExecutorService();
        AtomicInteger callbacks = new AtomicInteger();
        try (ParRuntime runtime = ParRuntime.builder()
                .recordTimings()
                .recordStats(name)
                .register(elements, rejecting)
                .register(combine, inline)
                .build()) {
            rejecting.shutdown();
            BatchCombinedResult<Integer, Integer> result = runtime.par(elements)
                    .mapAndCombine(
                            List.of(1),
                            value -> {
                                callbacks.incrementAndGet();
                                return value;
                            },
                            BatchOptions.timeout(name, Duration.ofSeconds(30))
                                    .closeGrace(Duration.ofSeconds(10))
                                    .joinPolicy(JoinPolicy.AWAIT_ALL),
                            runtime.par(combine),
                            values -> {
                                callbacks.incrementAndGet();
                                return values.get(0);
                            });

            assertEquals(0, callbacks.get());
            assertEquals(
                    FailureCause.Kind.SUBMISSION_REJECTED,
                    result.batchResult().results().get(0).failureCause().kind());
            assertEquals(
                    CancellationReason.Kind.ABORTED_BY_FAIL_FAST,
                    result.terminalResult().cancellationReason().kind());
            ParRuntimeStats stats = runtime.stats();
            ParRuntimeStats.Counts counts = stats.scope(name, ParRuntimeStats.Kind.COMBINED_BATCH);
            assertEquals(1L, stats.completedScopes());
            assertEquals(2L, stats.totalTasks());
            assertEquals(1L, counts.tasks().total());
            assertEquals(1L, counts.combine().total());
            assertUntimed(
                    counts.timings().tasks(), result.batchResult().completions().get(0));
            assertUntimed(counts.timings().combine(), result.terminal());
        } finally {
            rejecting.shutdownNow();
            inline.shutdownNow();
        }
    }

    private static void assertUntimed(ParRuntimeStats.TaskTimings timings, TaskExitObservation<?> observation) {
        if (observation != null) {
            assertEquals(0L, observation.startTimeNanos());
            assertEquals(0L, observation.endTimeNanos());
        }
        assertEquals(observation == null ? 0L : 1L, timings.neverStarted());
        assertEquals(observation == null ? 1L : 0L, timings.missingObservations());
        assertEquals(1L, timings.untimed());
        for (ParRuntimeStats.Timer timer : List.of(
                timings.waitDuration(),
                timings.executionDuration(),
                timings.preSubmissionDuration(),
                timings.dispatchDuration())) {
            assertEquals(0L, timer.count());
            assertEquals(0.0, timer.totalNanos());
        }
    }
}

package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.*;

import com.google.common.util.concurrent.SettableFuture;
import com.google.common.util.concurrent.Uninterruptibles;
import io.github.monadrome.parallelinscope.BatchOptions;
import io.github.monadrome.parallelinscope.BatchRaceResult;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.ParRuntimeStats;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0106")
class C0106CancelledRaceTimingFreezeContractTest {
    @Test
    void keepsTheMissingObservationAndTimingsFrozenAfterExit() throws Exception {
        ParId id = ParId.of("worker");
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicBoolean leftThroughGate = new AtomicBoolean();
        SettableFuture<Void> cancel = SettableFuture.create();
        ExecutorService worker = Executors.newSingleThreadExecutor();
        ExecutorService caller = Executors.newSingleThreadExecutor();
        try (ParRuntime runtime =
                ParRuntime.builder().recordTimings().register(id, worker).build()) {
            try {
                Future<BatchRaceResult<Integer>> pending = caller.submit(() -> runtime.par(id)
                        .raceK(
                                1,
                                List.of(1),
                                value -> {
                                    entered.countDown();
                                    leftThroughGate.set(
                                            Uninterruptibles.awaitUninterruptibly(release, 45, TimeUnit.SECONDS));
                                    return value;
                                },
                                BatchOptions.timeout("held-candidate", Duration.ofSeconds(30))
                                        .closeGrace(Duration.ZERO)
                                        .cancelOn(cancel)));
                assertTrue(entered.await(10, TimeUnit.SECONDS));
                assertTrue(cancel.set(null));
                BatchRaceResult<Integer> result = pending.get(10, TimeUnit.SECONDS);
                assertNotNull(result.results().get(0).cancellationReason());
                assertFalse(result.executionExitConfirmed());
                assertFrozen(result, runtime.stats());

                release.countDown();
                runtime.close();
                assertTrue(runtime.awaitQuiescence(Duration.ofSeconds(10)));
                assertTrue(leftThroughGate.get());
                assertFrozen(result, runtime.stats());
            } finally {
                release.countDown();
                cancel.set(null);
            }
        } finally {
            caller.shutdownNow();
            worker.shutdownNow();
        }
    }

    private static void assertFrozen(BatchRaceResult<Integer> result, ParRuntimeStats stats) {
        assertNull(result.completions().get(0));
        assertTrue(stats.timingsEnabled());
        assertEquals(1L, stats.completedScopes());
        assertEquals(1L, stats.totalTasks());
        ParRuntimeStats.Counts counts = stats.scope("other", ParRuntimeStats.Kind.RACE);
        assertEquals(1L, counts.tasks().cancelled());
        assertEquals(1L, counts.unconfirmedExits());
        ParRuntimeStats.TaskTimings timings = counts.timings().tasks();
        assertEquals(1L, timings.missingObservations());
        assertEquals(0L, timings.neverStarted());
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

package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.monadrome.parallelinscope.BatchOptions;
import io.github.monadrome.parallelinscope.BatchRaceResult;
import io.github.monadrome.parallelinscope.CancellationReason;
import io.github.monadrome.parallelinscope.FailureCause;
import io.github.monadrome.parallelinscope.Par;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.ParRuntimeStats;
import io.github.monadrome.parallelinscope.TaskBatchResult;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0100")
class C0100RuntimeStatisticsMixedRaceContractTest {

    /*
     * CONTRACT-TDD-003 / C-0003
     * Preconditions: Two race candidates remain running despite interruption;
     * a failure precedes the winner. Later callers start concurrently.
     * Observations: Race counters before reading the result, after execution
     * exits, and cumulative counts after all concurrent calls return.
     * Expected: The successful race records its failure, two quorum
     * cancellations, and two permanently counted unconfirmed exits; every
     * concurrent call contributes once.
     * Uncertainties: Counters are sampled after calls settle; no atomic
     * cross-counter snapshot is assumed during concurrent updates.
     */
    @Test
    void raceAndConcurrentCallsContributeWithoutResultObservation() throws Exception {
        ExecutorService workers = Executors.newFixedThreadPool(8);
        ExecutorService raceCaller = Executors.newSingleThreadExecutor(task -> {
            Thread thread = new Thread(task, "contract-race-caller");
            thread.setDaemon(true);
            return thread;
        });
        CountDownLatch blockersStarted = new CountDownLatch(2);
        CountDownLatch blockersExited = new CountDownLatch(2);
        CountDownLatch releaseBlockers = new CountDownLatch(1);
        try {
            ParId id = ParId.of("workers");
            try (ParRuntime runtime = ParRuntime.builder()
                    .register(id, workers)
                    .defaultPar(id)
                    .recordStats("race", "concurrent")
                    .build()) {
                try {
                    Par par = runtime.defaultPar();
                    ParRuntimeStats stats = runtime.stats();

                    AtomicInteger nextRole = new AtomicInteger();
                    AtomicInteger failureIndex = new AtomicInteger(-1);
                    IllegalArgumentException intendedFailure = new IllegalArgumentException("prior failure");
                    Future<BatchRaceResult<Integer>> raceFuture =
                            raceCaller.submit(() -> par.batch(BatchOptions.timeout("race", Duration.ofSeconds(15))
                                            .parallelism(3)
                                            .closeGrace(Duration.ofMillis(250)))
                                    .map(Arrays.asList(0, 1, 2, 3), value -> {
                                        int role = nextRole.getAndIncrement();
                                        if (role == 0) {
                                            failureIndex.set(value);
                                            try {
                                                if (!blockersStarted.await(10, TimeUnit.SECONDS)) {
                                                    throw new IllegalStateException("blockers did not start");
                                                }
                                            } catch (InterruptedException e) {
                                                Thread.currentThread().interrupt();
                                                throw new IllegalStateException(e);
                                            }
                                            throw intendedFailure;
                                        }
                                        if (role == 1 || role == 2) {
                                            blockersStarted.countDown();
                                            boolean interrupted = false;
                                            try {
                                                while (true) {
                                                    try {
                                                        if (!releaseBlockers.await(30, TimeUnit.SECONDS)) {
                                                            throw new IllegalStateException("blocker was not released");
                                                        }
                                                        break;
                                                    } catch (InterruptedException e) {
                                                        interrupted = true;
                                                    }
                                                }
                                                return value;
                                            } finally {
                                                blockersExited.countDown();
                                                if (interrupted) {
                                                    Thread.currentThread().interrupt();
                                                }
                                            }
                                        }
                                        return 99;
                                    })
                                    .raceK(1));
                    // Allow caller startup before the operation deadline and close grace.
                    BatchRaceResult<Integer> race = raceFuture.get(30, TimeUnit.SECONDS);
                    assertEquals(0L, blockersStarted.getCount());

                    ParRuntimeStats.Counts raceCounts = stats.scope("race", ParRuntimeStats.Kind.RACE);
                    assertEquals(1L, stats.completedScopes());
                    assertEquals(0L, stats.failedScopes());
                    assertEquals(1L, raceCounts.tasks().successful());
                    assertEquals(1L, raceCounts.tasks().failed(FailureCause.Kind.USER_CODE_FAILURE));
                    assertEquals(2L, raceCounts.tasks().cancelled(CancellationReason.Kind.QUORUM_REACHED));
                    assertEquals(2L, stats.cancelledTasks());
                    assertEquals(2L, raceCounts.unconfirmedExits());
                    assertEquals(2L, stats.unconfirmedExits());

                    assertEquals(1L, raceCounts.unconfirmed().successful());
                    assertEquals(0L, raceCounts.confirmed().successful());
                    assertEquals(1, runtime.snapshot().unexitedExecutionSignals());
                    assertSame(
                            intendedFailure,
                            race.results().get(failureIndex.get()).throwable());
                    assertEquals(Collections.singletonList(99), race.winnerValuesOrThrow());
                    assertEquals(1L, stats.completedScopes());

                    releaseBlockers.countDown();
                    assertTrue(blockersExited.await(10, TimeUnit.SECONDS));
                    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                    while (runtime.snapshot().unexitedExecutionSignals() != 0 && System.nanoTime() < deadline) {
                        Thread.sleep(1);
                    }
                    assertEquals(0, runtime.snapshot().unexitedExecutionSignals());
                    assertEquals(2L, raceCounts.unconfirmedExits());
                    assertEquals(2L, stats.unconfirmedExits());
                    assertEquals(1L, raceCounts.unconfirmed().successful());
                    assertEquals(0L, raceCounts.confirmed().successful());

                    int callCount = 8;
                    for (int round = 0; round < 3; round++) {
                        ExecutorService callers = Executors.newFixedThreadPool(callCount);
                        CountDownLatch callersReady = new CountDownLatch(callCount);
                        CountDownLatch startCallers = new CountDownLatch(1);
                        CountDownLatch mappersEntered = new CountDownLatch(callCount);
                        CountDownLatch releaseMappers = new CountDownLatch(1);
                        try {
                            List<Future<TaskBatchResult<Integer>>> futures = new ArrayList<>();
                            for (int i = 0; i < callCount; i++) {
                                futures.add(callers.submit(() -> {
                                    callersReady.countDown();
                                    if (!startCallers.await(10, TimeUnit.SECONDS)) {
                                        throw new IllegalStateException("callers did not start");
                                    }
                                    return par.batch(BatchOptions.timeout("concurrent", Duration.ofSeconds(10))
                                                    .parallelism(1))
                                            .map(Collections.singletonList(1), value -> {
                                                mappersEntered.countDown();
                                                try {
                                                    if (!releaseMappers.await(10, TimeUnit.SECONDS)) {
                                                        throw new IllegalStateException("mappers not released");
                                                    }
                                                } catch (InterruptedException e) {
                                                    Thread.currentThread().interrupt();
                                                    throw new IllegalStateException(e);
                                                }
                                                return value + 1;
                                            })
                                            .runAll();
                                }));
                            }
                            assertTrue(callersReady.await(10, TimeUnit.SECONDS));
                            startCallers.countDown();
                            assertTrue(mappersEntered.await(10, TimeUnit.SECONDS));
                            releaseMappers.countDown();
                            List<TaskBatchResult<Integer>> results = new ArrayList<>();
                            for (Future<TaskBatchResult<Integer>> future : futures) {
                                results.add(future.get(15, TimeUnit.SECONDS));
                            }

                            assertEquals(1L + (long) (round + 1) * callCount, stats.completedScopes());
                            assertEquals(
                                    (long) (round + 1) * callCount,
                                    stats.scope("concurrent", ParRuntimeStats.Kind.BATCH)
                                            .tasks()
                                            .successful());
                            assertEquals(2L, stats.unconfirmedExits());
                            for (TaskBatchResult<Integer> result : results) {
                                assertEquals(Collections.singletonList(2), result.valuesOrThrow());
                            }
                            assertEquals(1L + (long) (round + 1) * callCount, stats.completedScopes());
                            assertEquals(
                                    (long) (round + 1) * callCount,
                                    stats.scope("concurrent", ParRuntimeStats.Kind.BATCH)
                                            .tasks()
                                            .successful());
                        } finally {
                            startCallers.countDown();
                            releaseMappers.countDown();
                            callers.shutdownNow();
                            assertTrue(callers.awaitTermination(15, TimeUnit.SECONDS));
                        }
                    }
                } finally {
                    releaseBlockers.countDown();
                }
            }
        } finally {
            releaseBlockers.countDown();
            raceCaller.shutdownNow();
            workers.shutdownNow();
        }
    }
}

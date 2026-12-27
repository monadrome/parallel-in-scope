package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.monadrome.parallelinscope.BatchRaceResult;
import io.github.monadrome.parallelinscope.CancellationReason;
import io.github.monadrome.parallelinscope.Checkpoints;
import io.github.monadrome.parallelinscope.ImmediateResult;
import io.github.monadrome.parallelinscope.LeanCancellationException;
import io.github.monadrome.parallelinscope.Par;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.ScopeTermination;
import io.github.monadrome.parallelinscope.TaskExitObservation;
import io.github.monadrome.parallelinscope.TaskTermination;
import java.time.Duration;
import java.util.Arrays;
import java.util.Collections;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(value = 30, unit = TimeUnit.SECONDS)
@Tag("C-0166")
class C0166QuorumCheckpointObservationsContractTest {
    @Test
    void quorumPreservesWinnerPositionAndCancelsHeldCandidate() throws Exception {
        verifyQuorum(false);
    }

    @Test
    void quorumInterruptsOpenAdapterAndPreservesBothFinalObservations() throws Exception {
        verifyQuorum(true);
    }

    private static void verifyQuorum(boolean cancelDuringWait) throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(2);
        ParRuntime runtime = null;
        CountDownLatch blockedCandidateEntered = new CountDownLatch(1);
        AtomicReference<InterruptedException> interruptedWait = new AtomicReference<>();
        AtomicBoolean interruptRestored = new AtomicBoolean();
        CountDownLatch release = cancelDuringWait
                ? new CountDownLatch(1) {
                    @Override
                    public boolean await(long timeout, TimeUnit unit) throws InterruptedException {
                        // The timed adapter has opened its interrupt window and entered the JDK wait.
                        blockedCandidateEntered.countDown();
                        try {
                            return super.await(timeout, unit);
                        } catch (InterruptedException interrupted) {
                            interruptedWait.set(interrupted);
                            throw interrupted;
                        }
                    }
                }
                : new CountDownLatch(1);
        AtomicReference<LeanCancellationException> checkpoint = new AtomicReference<>();

        try {
            ParId workers = ParId.of("workers");
            runtime = ParRuntime.builder().register(workers, executor).build();
            Par par = runtime.par(workers);

            BatchRaceResult<String> race = par.batch("positional-race", Duration.ofSeconds(20))
                    .parallelism(2)
                    .closeGrace(Duration.ofSeconds(5))
                    .map(Arrays.asList(0, 1), position -> {
                        if (position.intValue() == 0) {
                            if (!Checkpoints.checkAwait(blockedCandidateEntered, Duration.ofSeconds(5))) {
                                throw new IllegalStateException("second candidate did not enter");
                            }
                            return "accepted";
                        }

                        if (!cancelDuringWait) {
                            blockedCandidateEntered.countDown();
                        }
                        try {
                            if (!Checkpoints.checkAwait(release, Duration.ofSeconds(15))) {
                                throw new IllegalStateException("held candidate was not released");
                            }
                        } catch (LeanCancellationException cancelled) {
                            interruptRestored.set(Thread.currentThread().isInterrupted());
                            checkpoint.set(cancelled);
                            throw cancelled;
                        }
                        return "unexpected";
                    })
                    .raceK(1);

            assertEquals(ScopeTermination.Kind.SUCCESS, race.termination().kind());
            assertTrue(race.termination().successful());
            assertEquals(Collections.singletonList(0), race.winnerIndices());
            assertEquals(Collections.singletonList("accepted"), race.winnerValuesOrThrow());

            assertEquals(2, race.results().size());
            ImmediateResult<String> winner = race.results().get(0);
            ImmediateResult<String> held = race.results().get(1);
            assertTrue(winner.successful());
            assertEquals("accepted", winner.valueOrThrow());
            assertEquals(TaskTermination.Kind.CANCELLED, held.termination().kind());
            assertEquals(
                    CancellationReason.Kind.QUORUM_REACHED,
                    held.cancellationReason().kind());

            assertTrue(race.executionExitConfirmed());
            assertNotNull(checkpoint.get());
            if (cancelDuringWait) {
                assertNotNull(interruptedWait.get());
                assertSame(interruptedWait.get(), checkpoint.get().getCause());
                assertTrue(interruptRestored.get());
            }
            assertTrue(race.unexitedExecutions().isEmpty());
            assertEquals(2, race.completions().size());
            TaskExitObservation<String> winnerObservation = race.completions().get(0);
            TaskExitObservation<String> heldObservation = race.completions().get(1);
            assertNotNull(winnerObservation);
            assertNotNull(heldObservation);

            assertTrue(winnerObservation.successful());
            assertEquals("accepted", winnerObservation.result());
            assertEquals(
                    winner.termination().kind(), winnerObservation.termination().kind());
            assertEquals("accepted", winnerObservation.termination().value());
            assertFalse(heldObservation.successful());
            assertEquals(
                    held.termination().kind(), heldObservation.termination().kind());
            assertEquals(
                    CancellationReason.Kind.QUORUM_REACHED,
                    heldObservation.termination().cancellationReason().kind());
        } finally {
            release.countDown();
            try {
                if (runtime != null) {
                    runtime.close();
                }
            } finally {
                executor.shutdownNow();
                try {
                    executor.awaitTermination(10, TimeUnit.SECONDS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
        }
    }
}

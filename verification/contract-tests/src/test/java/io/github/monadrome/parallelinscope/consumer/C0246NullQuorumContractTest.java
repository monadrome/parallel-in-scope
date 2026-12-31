// CONTRACT-TDD-008 | C-08 Quorum
package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.common.util.concurrent.Uninterruptibles;
import io.github.monadrome.parallelinscope.BatchRaceResult;
import io.github.monadrome.parallelinscope.CancellationReason;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.ScopeTermination;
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

@Tag("C-0246")
class C0246NullQuorumContractTest {
    @Test
    public void nullWinnerAtSecondPositionCancelsRunningFirstCandidate() throws Exception {
        ExecutorService workers = Executors.newFixedThreadPool(2);
        CountDownLatch firstEntered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicBoolean winnerSawFirst = new AtomicBoolean();
        AtomicReference<Throwable> workerFailure = new AtomicReference<>();
        ParId id = ParId.of("race");

        try (ParRuntime runtime = ParRuntime.builder().register(id, workers).build()) {
            BatchRaceResult<String> race;
            try {
                race = runtime.par(id)
                        .batch("candidates", Duration.ofSeconds(15))
                        .parallelism(2)
                        .closeGrace(Duration.ZERO)
                        .<Integer, String>map(Arrays.asList(0, 1), input -> {
                            try {
                                if (input == 0) {
                                    firstEntered.countDown();
                                    if (!Uninterruptibles.awaitUninterruptibly(release, 10, TimeUnit.SECONDS)) {
                                        throw new AssertionError("Loser gate expired");
                                    }
                                    return "late";
                                }
                                if (!Uninterruptibles.awaitUninterruptibly(firstEntered, 3, TimeUnit.SECONDS)) {
                                    throw new AssertionError("First candidate never entered");
                                }
                                winnerSawFirst.set(true);
                                return null;
                            } catch (RuntimeException | Error failure) {
                                workerFailure.compareAndSet(null, failure);
                                throw failure;
                            }
                        })
                        .raceK(1);

                assertTrue(winnerSawFirst.get());
                assertEquals(1L, release.getCount());
                assertEquals(ScopeTermination.Kind.SUCCESS, race.termination().kind());
                assertEquals(Collections.singletonList(1), race.winnerIndices());
                assertEquals(Collections.singletonList((String) null), race.winnerValuesOrThrow());
                assertEquals(2, race.results().size());
                assertEquals(
                        CancellationReason.Kind.QUORUM_REACHED,
                        race.results().get(0).cancellationReason().kind());
                assertTrue(race.results().get(1).successful());
                assertNull(race.results().get(1).valueOrThrow());
            } finally {
                release.countDown();
            }
        } finally {
            release.countDown();
            workers.shutdownNow();
            assertTrue(workers.awaitTermination(3, TimeUnit.SECONDS));
            Throwable failure = workerFailure.get();
            if (failure != null) {
                throw new AssertionError("Candidate failed", failure);
            }
        }
    }
}

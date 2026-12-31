// CONTRACT-TDD-014 | C-08 | A null winner closes the submission window at quorum.
package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.monadrome.parallelinscope.BatchRaceResult;
import io.github.monadrome.parallelinscope.CancellationReason;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import java.time.Duration;
import java.util.Arrays;
import java.util.Collections;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0235")
class C0235QuorumHandoffContractTest {
    @Test
    void successfulNullStopsUnclaimedCandidatesBeforeHandoff() throws Exception {
        AtomicInteger submissions = new AtomicInteger();
        AtomicInteger calls = new AtomicInteger();
        AtomicInteger winningInput = new AtomicInteger(-1);
        ThreadPoolExecutor executor =
                new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<Runnable>()) {
                    @Override
                    public void execute(Runnable command) {
                        submissions.incrementAndGet();
                        super.execute(command);
                    }
                };
        ParId id = ParId.of("worker");

        try (ParRuntime runtime = ParRuntime.builder().register(id, executor).build()) {
            BatchRaceResult<String> race = runtime.par(id)
                    .batch("race", Duration.ofSeconds(10))
                    .parallelism(1)
                    .<Integer, String>map(Arrays.asList(0, 1, 2), index -> {
                        calls.incrementAndGet();
                        winningInput.compareAndSet(-1, index);
                        return null;
                    })
                    .raceK(1);

            assertTrue(race.termination().successful());
            assertEquals(1, submissions.get());
            assertEquals(1, calls.get());
            assertEquals(Collections.singletonList(winningInput.get()), race.winnerIndices());
            assertEquals(Collections.singletonList(null), race.winnerValuesOrThrow());
            assertEquals(3, race.results().size());
            for (int index = 0; index < race.results().size(); index++) {
                if (index == winningInput.get()) {
                    assertTrue(race.results().get(index).successful());
                    assertNull(race.results().get(index).valueOrThrow());
                } else {
                    assertEquals(
                            CancellationReason.Kind.QUORUM_REACHED,
                            race.results().get(index).cancellationReason().kind());
                }
            }
        } finally {
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
        }
    }
}

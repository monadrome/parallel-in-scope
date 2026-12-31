// CONTRACT-TDD-016 | C-08 | A cancelled race retains only its already accepted winners.
package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.common.util.concurrent.MoreExecutors;
import com.google.common.util.concurrent.SettableFuture;
import io.github.monadrome.parallelinscope.BatchRaceResult;
import io.github.monadrome.parallelinscope.CancellationReason;
import io.github.monadrome.parallelinscope.Checkpoints;
import io.github.monadrome.parallelinscope.LeanCancellationException;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import java.time.Duration;
import java.util.Arrays;
import java.util.Collections;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0236")
class C0236CancelledQuorumContractTest {
    @Test
    void valueReturnedAfterConfirmedRequestCannotBecomeAWinner() throws Exception {
        ExecutorService executor = MoreExecutors.newDirectExecutorService();
        SettableFuture<Void> signal = SettableFuture.create();
        AtomicInteger calls = new AtomicInteger();
        AtomicInteger winner = new AtomicInteger(-1);
        CompletableFuture<Boolean> confirmed = new CompletableFuture<>();
        ParId id = ParId.of("inline");

        try (ParRuntime runtime = ParRuntime.builder().register(id, executor).build()) {
            BatchRaceResult<Integer> race = runtime.par(id)
                    .batch("race", Duration.ofSeconds(10))
                    .parallelism(1)
                    .cancelOn(signal)
                    .map(Arrays.asList(0, 1, 2), index -> {
                        if (calls.incrementAndGet() == 1) {
                            winner.set(index);
                            return 10;
                        }
                        try {
                            assertTrue(signal.cancel(false));
                            Thread.interrupted();
                            assertThrows(LeanCancellationException.class, Checkpoints::checkpoint);
                            confirmed.complete(true);
                        } catch (Throwable failure) {
                            confirmed.completeExceptionally(failure);
                        } finally {
                            Thread.interrupted();
                        }
                        return 20;
                    })
                    .raceK(2);

            assertTrue(confirmed.get(3, TimeUnit.SECONDS));
            assertEquals(2, calls.get());
            assertEquals(
                    CancellationReason.Kind.CANCELLED_BY_CALLER,
                    race.termination().cancellationReason().kind());
            assertEquals(Collections.singletonList(winner.get()), race.winnerIndices());
            assertEquals(Integer.valueOf(10), race.results().get(winner.get()).valueOrThrow());
            assertThrows(CancellationException.class, race::winnerValuesOrThrow);
        } finally {
            Thread.interrupted();
            executor.shutdownNow();
        }
    }
}

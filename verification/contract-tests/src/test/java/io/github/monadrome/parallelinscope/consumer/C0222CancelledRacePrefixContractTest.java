package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0222")
class C0222CancelledRacePrefixContractTest {
    @Test
    void freezesAcceptedPrefixBeforeLateResponse() {
        ExecutorService direct = MoreExecutors.newDirectExecutorService();
        ParId id = ParId.of("direct");
        SettableFuture<Void> request = SettableFuture.create();
        List<Integer> entered = new ArrayList<>();
        AtomicBoolean acknowledged = new AtomicBoolean();
        try (ParRuntime runtime = ParRuntime.builder().register(id, direct).build()) {
            BatchRaceResult<Integer> race = runtime.par(id)
                    .batch("prefix", Duration.ofSeconds(10))
                    .parallelism(1)
                    .cancelOn(request)
                    .map(Arrays.asList(0, 1, 2, 3), position -> {
                        entered.add(position);
                        if (entered.size() == 2) {
                            request.set(null);
                            try {
                                Checkpoints.checkpoint();
                            } catch (LeanCancellationException expected) {
                                acknowledged.set(true);
                            }
                        }
                        return position + 10;
                    })
                    .raceK(3);
            assertTrue(acknowledged.get());
            assertEquals(2, entered.size());
            assertEquals(
                    CancellationReason.Kind.CANCELLED_BY_CALLER,
                    race.termination().cancellationReason().kind());
            assertEquals(Collections.singletonList(entered.get(0)), race.winnerIndices());
            assertEquals(4, race.results().size());
            assertTrue(race.results().get(entered.get(0)).successful());
            assertFalse(race.winnerIndices().contains(entered.get(1)));
            assertThrows(CancellationException.class, race::winnerValuesOrThrow);
        } finally {
            direct.shutdownNow();
            Thread.interrupted();
        }
    }
}

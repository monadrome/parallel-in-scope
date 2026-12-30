package io.github.monadrome.parallelinscope.consumer;

import static io.github.monadrome.parallelinscope.CancellationReason.Kind.DEADLINE_EXCEEDED;
import static java.util.Arrays.asList;
import static java.util.Collections.singletonList;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.monadrome.parallelinscope.BatchRaceResult;
import io.github.monadrome.parallelinscope.Checkpoints;
import io.github.monadrome.parallelinscope.ImmediateResult;
import io.github.monadrome.parallelinscope.LeanCancellationException;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0198")
class C0198RaceExpiryAfterWinContractTest extends DeadlineScopeFixture {
    @Test
    void returningAValueAfterConfirmedTimeoutCannotAddAWinner() throws Exception {
        AtomicBoolean acknowledged = new AtomicBoolean();
        BatchRaceResult<Integer> race = bounded(workers.submit(() -> inline.batch("late-value", SHORT)
                .parallelism(1)
                .map(asList(1, 2, 3), x -> {
                    if (x == 2) {
                        try {
                            Checkpoints.checkSleep(LONG);
                        } catch (LeanCancellationException expired) {
                            acknowledged.set(true);
                        }
                    }
                    return x;
                })
                .raceK(2)));
        assertTrue(acknowledged.get());
        cancelled(race.termination(), DEADLINE_EXCEEDED);
        assertEquals(singletonList(0), race.winnerIndices());
        assertTrue(race.results().get(0).successful());
        ImmediateResult<Integer> late = race.results().get(1);
        if (late.successful()) {
            assertEquals(Integer.valueOf(2), late.valueOrThrow());
        } else {
            cancelled(late, DEADLINE_EXCEEDED);
        }
        cancelled(race.results().get(2), DEADLINE_EXCEEDED);
        assertThrows(CancellationException.class, race::winnerValuesOrThrow);
    }
}

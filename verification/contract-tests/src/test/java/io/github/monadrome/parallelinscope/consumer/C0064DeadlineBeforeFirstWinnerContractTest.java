package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.monadrome.parallelinscope.BatchOptions;
import io.github.monadrome.parallelinscope.BatchRaceResult;
import io.github.monadrome.parallelinscope.CancellationReason;
import io.github.monadrome.parallelinscope.Checkpoints;
import io.github.monadrome.parallelinscope.JoinPolicy;
import io.github.monadrome.parallelinscope.ScopeTermination;
import java.time.Duration;
import java.util.Collections;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** A race that expires before any acceptance reports deadline cancellation on the result and value read. */
@Tag("C-0064")
class C0064DeadlineBeforeFirstWinnerContractTest extends RaceAndBatchFixture {

    @Test
    void rc05EffectiveDeadlineCancelsRaceWithNoPossibleEarlySuccess() {
        withPar(par -> {
            CountDownLatch closed = new CountDownLatch(1);
            try {
                BatchOptions opts = BatchOptions.timeout("deadline", Duration.ofMillis(200))
                        .parallelism(1)
                        .joinPolicy(JoinPolicy.FAIL_FAST)
                        .closeGrace(Duration.ofSeconds(2));
                BatchRaceResult<Boolean> race = par.raceK(
                        1,
                        Collections.singletonList(0),
                        x -> Checkpoints.checkAwait(closed, 8, TimeUnit.SECONDS),
                        opts);
                assertEquals(ScopeTermination.Kind.CANCELLED, race.termination().kind());
                assertEquals(
                        CancellationReason.Kind.DEADLINE_EXCEEDED,
                        race.termination().cancellationReason().kind());
                assertThrows(CancellationException.class, race::winnerValuesOrThrow);
            } finally {
                closed.countDown();
            }
        });
    }
}

package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.monadrome.parallelinscope.BatchRaceResult;
import io.github.monadrome.parallelinscope.CancellationReason;
import io.github.monadrome.parallelinscope.ScopeTermination;
import java.util.List;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** Dispatching retained commands after a win leaves the winner and all loser cancellations intact. */
@Tag("C-0059")
class C0059QuorumLateDispatchContractTest extends StoppedBatchFixture {

    @Test
    void winningRacePreventsQueuedAndUnsubmittedLosers() throws Exception {
        exercise(2, par -> {
            Future<BatchRaceResult<Integer>> call = submit(() ->
                    par.batch(options(2)).map(INPUT, i -> mapValue(i, false)).raceK(1));
            Runnable queued = executor.takeAccepted();
            finish(dispatch(executor.takeAccepted()));
            BatchRaceResult<Integer> race = finish(call);
            int atReturn = executor.attempts.get();
            assertTrue(atReturn == 2 || atReturn == 3);
            finish(dispatch(queued));
            if (atReturn == 3) {
                finish(dispatch(executor.takeAccepted()));
            }
            assertEquals(ScopeTermination.Kind.SUCCESS, race.termination().kind());
            int winner = entered.get(0);
            assertEquals(List.of(winner), race.winnerIndices());
            assertEquals(List.of(100 + winner), race.winnerValuesOrThrow());
            for (int i : INPUT) {
                if (i == winner) {
                    succeeded(race.results().get(i), i);
                } else {
                    cancelled(race.results().get(i), CancellationReason.Kind.QUORUM_REACHED);
                }
            }
            assertTrue(race.executionExitConfirmed());
            assertTrue(race.unexitedExecutions().isEmpty());
            observations(race.results(), race.completions(), List.of(winner));
            effects(atReturn, List.of(winner));
        });
    }
}

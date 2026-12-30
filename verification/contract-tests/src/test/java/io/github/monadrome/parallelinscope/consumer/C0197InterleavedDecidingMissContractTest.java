package io.github.monadrome.parallelinscope.consumer;

import static io.github.monadrome.parallelinscope.CancellationReason.Kind.ABORTED_BY_FAIL_FAST;
import static java.util.Arrays.asList;
import static java.util.Collections.singletonList;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.monadrome.parallelinscope.BatchRaceResult;
import io.github.monadrome.parallelinscope.ScopeTermination;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0197")
class C0197InterleavedDecidingMissContractTest extends DeadlineScopeFixture {
    @Test
    void theMissMakingQuorumImpossibleSuppliesTheFailure() {
        IllegalStateException early = new IllegalStateException("early");
        IllegalArgumentException deciding = new IllegalArgumentException("deciding");
        BatchRaceResult<Integer> race = inline.batch("impossible", LONG)
                .parallelism(1)
                .map(asList(0, 1, 2, 3), x -> {
                    if (x == 0) {
                        throw early;
                    }
                    if (x == 2) {
                        throw deciding;
                    }
                    return x;
                })
                .raceK(3);
        assertEquals(ScopeTermination.Kind.FAILED, race.termination().kind());
        assertSame(deciding, race.termination().failure());
        assertSame(deciding, assertThrows(IllegalArgumentException.class, race::winnerValuesOrThrow));
        assertSame(early, race.results().get(0).failureCause().cause());
        assertEquals(singletonList(1), race.winnerIndices());
        cancelled(race.results().get(3), ABORTED_BY_FAIL_FAST);
    }
}

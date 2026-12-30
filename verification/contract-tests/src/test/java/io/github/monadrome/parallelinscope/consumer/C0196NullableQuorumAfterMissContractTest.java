package io.github.monadrome.parallelinscope.consumer;

import static io.github.monadrome.parallelinscope.CancellationReason.Kind.QUORUM_REACHED;
import static java.util.Arrays.asList;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.monadrome.parallelinscope.BatchRaceResult;
import io.github.monadrome.parallelinscope.ScopeTermination;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0196")
class C0196NullableQuorumAfterMissContractTest extends DeadlineScopeFixture {
    @Test
    void aMissAndRepeatedNullValuesAreIndependentPositions() {
        IllegalStateException miss = new IllegalStateException("miss");
        BatchRaceResult<String> race = inline.batch("quorum", LONG)
                .parallelism(1)
                .<Integer, String>map(asList(0, 1, 1, 2), x -> {
                    if (x == 0) {
                        throw miss;
                    }
                    return null;
                })
                .raceK(2);
        assertEquals(ScopeTermination.Kind.SUCCESS, race.termination().kind());
        assertEquals(asList(1, 2), race.winnerIndices());
        assertEquals(asList(null, null), race.winnerValuesOrThrow());
        assertSame(miss, race.results().get(0).failureCause().cause());
        assertTrue(race.results().get(1).successful());
        assertTrue(race.results().get(2).successful());
        cancelled(race.results().get(3), QUORUM_REACHED);
    }
}

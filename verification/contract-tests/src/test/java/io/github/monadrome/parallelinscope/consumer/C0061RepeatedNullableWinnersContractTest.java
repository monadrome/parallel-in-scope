package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.common.collect.ImmutableList;
import io.github.monadrome.parallelinscope.BatchRaceResult;
import io.github.monadrome.parallelinscope.ImmediateResult;
import io.github.monadrome.parallelinscope.ScopeTermination;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** Repeated inputs retain distinct positions and aligned nullable values with a one-slot window. */
@Tag("C-0061")
class C0061RepeatedNullableWinnersContractTest extends RaceAndBatchFixture {

    private static void checkReadOnly(Collection<?> contents) {
        assertThrows(UnsupportedOperationException.class, contents::clear);
    }

    @Test
    void rc02RepeatedInputsAndNullSuccessesCountAsDistinctImmutableWinners() {
        withPar(par -> {
            List<String> inputs = Arrays.asList("same", "different", "same");
            BatchRaceResult<String> race = par.batch(options(1))
                    .map(inputs, x -> x.equals("same") ? null : x)
                    .raceK(3);

            assertEquals(ScopeTermination.Kind.SUCCESS, race.termination().kind());
            ImmutableList<Integer> indices = race.winnerIndices();
            ImmutableList<ImmediateResult<String>> entries = race.results();
            assertEquals(3, indices.size());
            assertEquals(3, entries.size());
            assertTrue(indices.containsAll(Arrays.asList(0, 1, 2)));
            List<String> expected = Arrays.asList(null, "different", null);
            List<String> winners = race.winnerValuesOrThrow();
            assertEquals(3, winners.size());
            for (int i = 0; i < 3; i++) {
                assertTrue(entries.get(i).successful());
                assertEquals(expected.get(i), entries.get(i).valueOrThrow());
                assertEquals(expected.get(indices.get(i)), winners.get(i));
            }
            Collection<Integer> indexView = indices;
            Collection<ImmediateResult<String>> resultView = entries;
            checkReadOnly(indexView);
            checkReadOnly(resultView);
        });
    }
}

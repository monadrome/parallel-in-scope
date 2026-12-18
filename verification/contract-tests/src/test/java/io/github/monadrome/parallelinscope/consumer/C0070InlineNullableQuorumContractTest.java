package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.monadrome.parallelinscope.BatchRaceResult;
import io.github.monadrome.parallelinscope.CancellationReason;
import io.github.monadrome.parallelinscope.ScopeTermination;
import io.github.monadrome.parallelinscope.TaskTermination;
import java.util.Arrays;
import java.util.Collections;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** Two inline null successes close the initial window and every remaining position reports quorum cancellation. */
@Tag("C-0070")
class C0070InlineNullableQuorumContractTest extends InlineAdmissionFixture {

    @Test
    void wc03InlineQuorumClosesAdmissionPartwayThroughInitialWindow() {
        withInlinePar((par, executor) -> {
            AtomicInteger entries = new AtomicInteger();
            BatchRaceResult<String> race = par.raceK(
                    2,
                    INPUT,
                    value -> {
                        entries.incrementAndGet();
                        return (String) null;
                    },
                    options("wc03", 4));

            assertEquals(2, executor.submissions.get());
            assertEquals(2, entries.get());
            assertEquals(ScopeTermination.Kind.SUCCESS, race.termination().kind());
            assertEquals(Arrays.asList(0, 1), race.winnerIndices());
            assertEquals(Collections.nCopies(2, null), race.winnerValuesOrThrow());
            assertEquals(INPUT.size(), race.results().size());
            for (int i = 0; i < 2; i++) {
                assertEquals(
                        TaskTermination.Kind.SUCCESS,
                        race.results().get(i).termination().kind());
            }
            for (int i = 2; i < INPUT.size(); i++) {
                assertCancelled(race.results().get(i), CancellationReason.Kind.QUORUM_REACHED);
            }
        });
    }
}

package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.monadrome.parallelinscope.BatchRaceResult;
import io.github.monadrome.parallelinscope.CancellationReason;
import io.github.monadrome.parallelinscope.ImmediateResult;
import io.github.monadrome.parallelinscope.ScopeTermination;
import io.github.monadrome.parallelinscope.TaskTermination;
import java.util.Arrays;
import java.util.Collections;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** An earlier accepted value remains readable when the second miss makes quorum impossible. */
@Tag("C-0062")
class C0062DecidingMissAfterSuccessContractTest extends RaceAndBatchFixture {

    @Test
    void rc03SecondMissDecidesImpossibilityAndPreservesAcceptedPrefix() {
        withPar(par -> {
            AtomicInteger invocation = new AtomicInteger();
            AtomicReference<Integer> firstPosition = new AtomicReference<>();
            RuntimeException firstMiss = new IllegalStateException("first miss");
            RuntimeException decidingMiss = new IllegalArgumentException("deciding miss");
            BatchRaceResult<Integer> race = par.raceK(
                    3,
                    Arrays.asList(0, 1, 2, 3),
                    pos -> {
                        int turn = invocation.getAndIncrement();
                        if (turn == 0) {
                            firstPosition.set(pos);
                            return pos;
                        }
                        throw turn == 1 ? firstMiss : decidingMiss;
                    },
                    options(1));

            assertEquals(ScopeTermination.Kind.FAILED, race.termination().kind());
            assertSame(decidingMiss, race.termination().failureCause().cause());
            assertSame(decidingMiss, assertThrows(IllegalArgumentException.class, race::winnerValuesOrThrow));
            assertEquals(Collections.singletonList(firstPosition.get()), race.winnerIndices());
            assertEquals(
                    firstPosition.get(), race.results().get(firstPosition.get()).valueOrThrow());
            assertTrue(race.results().stream().anyMatch(r -> r.throwable() == firstMiss));
            for (ImmediateResult<Integer> entry : race.results()) {
                if (entry.termination().kind() == TaskTermination.Kind.CANCELLED) {
                    assertEquals(
                            CancellationReason.Kind.ABORTED_BY_FAIL_FAST,
                            entry.cancellationReason().kind());
                }
            }
        });
    }
}

// CONTRACT-TDD-008 | Primary source C-08
package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.common.util.concurrent.MoreExecutors;
import io.github.monadrome.parallelinscope.BatchRaceResult;
import io.github.monadrome.parallelinscope.CancellationReason;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.ScopeTermination;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutorService;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0249")
class C0249DecidingMissContractTest {
    @Test
    void secondMissDecidesImpossibleQuorumAndKeepsAcceptedNull() throws Exception {
        ExecutorService direct = MoreExecutors.newDirectExecutorService();
        ParId id = ParId.of("inline");
        List<Integer> inputs = Arrays.asList(0, 1, 2, 3);
        List<Integer> entered = new ArrayList<>();
        RuntimeException first = new IllegalStateException("first miss");
        RuntimeException deciding = new IllegalArgumentException("deciding miss");

        try (ParRuntime runtime = ParRuntime.builder().register(id, direct).build()) {
            BatchRaceResult<String> race = runtime.par(id)
                    .batch("quorum", Duration.ofSeconds(10))
                    .parallelism(1)
                    .<Integer, String>map(inputs, index -> {
                        entered.add(index);
                        switch (entered.size()) {
                            case 1:
                                throw first;
                            case 2:
                                return null;
                            case 3:
                                throw deciding;
                            default:
                                throw new AssertionError("Unexpected fourth execution");
                        }
                    })
                    .raceK(3);

            assertEquals(3, entered.size());
            assertEquals(4, race.results().size());
            int firstIndex = entered.get(0);
            int nullIndex = entered.get(1);
            int decidingIndex = entered.get(2);
            List<Integer> remaining = new ArrayList<>(inputs);
            remaining.removeAll(entered);
            assertEquals(1, remaining.size());

            assertEquals(ScopeTermination.Kind.FAILED, race.termination().kind());
            assertSame(deciding, race.termination().failure());
            assertSame(first, race.results().get(firstIndex).throwable());
            assertSame(deciding, race.results().get(decidingIndex).throwable());
            assertTrue(race.results().get(nullIndex).successful());
            assertNull(race.results().get(nullIndex).valueOrThrow());
            assertEquals(Collections.singletonList(nullIndex), race.winnerIndices());
            assertEquals(
                    CancellationReason.Kind.ABORTED_BY_FAIL_FAST,
                    race.results().get(remaining.get(0)).cancellationReason().kind());
            assertSame(deciding, assertThrows(IllegalArgumentException.class, race::winnerValuesOrThrow));
        } finally {
            direct.shutdownNow();
        }
    }
}

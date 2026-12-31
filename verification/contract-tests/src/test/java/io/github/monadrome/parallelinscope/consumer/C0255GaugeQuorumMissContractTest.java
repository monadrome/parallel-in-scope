// CONTRACT-TDD-208 | C-08 Quorum
package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.common.util.concurrent.MoreExecutors;
import io.github.monadrome.parallelinscope.BatchRaceResult;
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

@Tag("C-0255")
class C0255GaugeQuorumMissContractTest {
    @Test
    void decisiveMissPreservesEarlierSuccessfulNull() throws Exception {
        ExecutorService direct = MoreExecutors.newDirectExecutorService();
        ParId id = ParId.of("inline");
        List<Integer> visited = new ArrayList<>();
        IllegalArgumentException earlier = new IllegalArgumentException("first miss");
        IllegalStateException deciding = new IllegalStateException("deciding miss");

        try (ParRuntime runtime = ParRuntime.builder().register(id, direct).build()) {
            BatchRaceResult<String> race = runtime.par(id)
                    .batch("race", Duration.ofSeconds(10))
                    .parallelism(1)
                    .<Integer, String>map(Arrays.asList(0, 1, 2), index -> {
                        visited.add(index);
                        if (visited.size() == 1) {
                            return null;
                        }
                        if (visited.size() == 2) {
                            throw earlier;
                        }
                        throw deciding;
                    })
                    .raceK(2);

            assertEquals(3, visited.size());
            assertEquals(ScopeTermination.Kind.FAILED, race.termination().kind());
            assertSame(deciding, race.termination().failure());
            assertSame(deciding, assertThrows(IllegalStateException.class, race::winnerValuesOrThrow));
            assertEquals(Collections.singletonList(visited.get(0)), race.winnerIndices());
            assertTrue(race.results().get(visited.get(0)).successful());
            assertNull(race.results().get(visited.get(0)).valueOrThrow());
            assertSame(earlier, race.results().get(visited.get(1)).throwable());
            assertSame(deciding, race.results().get(visited.get(2)).throwable());
        } finally {
            direct.shutdownNow();
        }
    }
}

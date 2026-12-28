package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.common.util.concurrent.MoreExecutors;
import io.github.monadrome.parallelinscope.JoinPolicy;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.ParRuntimeStats.Kind;
import io.github.monadrome.parallelinscope.ScopeLifecycleMetrics.Stage;
import java.time.Duration;
import java.util.AbstractCollection;
import java.util.Iterator;
import java.util.List;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0183")
class C0183RaceAttemptBoundaryContractTest {
    @Test
    void distinguishesInvalidQuorumFromOwnedSnapshotFailure() {
        var service = MoreExecutors.newDirectExecutorService();
        var id = ParId.of("inline");
        try (var runtime = ParRuntime.builder()
                .register(id, service)
                .recordScopeLifecycleMetrics()
                .build()) {
            var input = new AbstractCollection<Integer>() {
                boolean accessed;

                @Override
                public int size() {
                    accessed = true;
                    return 1;
                }

                @Override
                public Iterator<Integer> iterator() {
                    accessed = true;
                    return List.of(7).iterator();
                }
            };
            var counts = runtime.scopeLifecycleMetrics().scope(Kind.RACE);
            var race = runtime.par(id)
                    .batch("quorum", Duration.ofSeconds(30))
                    .joinPolicy(JoinPolicy.FAIL_FAST)
                    .map(input, x -> x);
            assertThrows(IllegalArgumentException.class, () -> race.raceK(0));
            assertFalse(input.accessed);
            assertEquals(0L, counts.started());
            assertEquals(0L, counts.cleanupAttempts());

            assertThrows(IllegalArgumentException.class, () -> race.raceK(2));
            assertTrue(input.accessed);
            assertEquals(1L, counts.started());
            assertEquals(1L, counts.undelivered(Stage.STARTUP));
            assertThrows(IllegalStateException.class, () -> race.raceK(1));
            assertEquals(1L, counts.started());
            assertEquals(0L, counts.delivered());
            assertEquals(1L, counts.cleanupAttempts());
            for (var stage : Stage.values()) {
                long expected = stage == Stage.STARTUP ? 1L : 0L;
                assertEquals(expected, counts.undelivered(stage), stage.name());
                assertEquals(expected, counts.undeliveredDuration(stage).count(), stage.name());
            }
            assertEquals(0L, runtime.stats().completedScopes());
            assertEquals(
                    0L,
                    runtime.stats()
                            .scope("other", Kind.RACE)
                            .timings()
                            .scopeDuration()
                            .count());
        } finally {
            service.shutdownNow();
        }
    }
}

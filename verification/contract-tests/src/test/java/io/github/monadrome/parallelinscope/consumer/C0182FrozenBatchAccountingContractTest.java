package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.common.util.concurrent.MoreExecutors;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.ParRuntimeStats.Kind;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0182")
class C0182FrozenBatchAccountingContractTest {
    @Test
    void countsEachFrozenResultOnceAcrossReadsAndClose() {
        var service = MoreExecutors.newDirectExecutorService();
        var id = ParId.of("inline");
        try (var runtime = ParRuntime.builder()
                .register(id, service)
                .recordScopeLifecycleMetrics()
                .build()) {
            var par = runtime.par(id);
            var metrics = runtime.scopeLifecycleMetrics();
            var plain = metrics.scope(Kind.BATCH);
            var combined = metrics.scope(Kind.COMBINED_BATCH);
            var timeout = Duration.ofSeconds(30);
            assertEquals(0L, plain.started());
            assertEquals(0L, combined.started());

            var empty =
                    par.batch("empty", timeout).map(List.<Integer>of(), x -> x).runAll();
            assertEquals(1L, plain.delivered());
            assertTrue(empty.valuesOrThrow().isEmpty());
            var failed = par.batch("broken", timeout)
                    .<Integer, Integer>map(List.of(1), x -> {
                        throw new IllegalArgumentException("task");
                    })
                    .combine(par, values -> values.size())
                    .runAll();
            assertEquals(1L, combined.delivered());
            assertEquals(2L, runtime.stats().completedScopes());
            assertFalse(failed.termination().successful());
            assertThrows(Exception.class, failed::terminalValueOrThrow);

            runtime.close();
            runtime.close();
            assertFalse(service.isShutdown());
            assertEquals(1L, plain.started());
            assertEquals(1L, plain.delivered());
            assertEquals(0L, plain.cleanupAttempts());
            assertEquals(1L, combined.started());
            assertEquals(1L, combined.delivered());
            var stats = runtime.stats();
            assertTrue(stats.timingsEnabled());
            assertEquals(2L, stats.completedScopes());
            assertEquals(1L, stats.successfulScopes());
            assertEquals(1L, stats.failedScopes());
            for (var kind : List.of(Kind.BATCH, Kind.COMBINED_BATCH)) {
                assertEquals(
                        1L, stats.scope("other", kind).timings().scopeDuration().count());
            }
        } finally {
            service.shutdownNow();
        }
    }
}

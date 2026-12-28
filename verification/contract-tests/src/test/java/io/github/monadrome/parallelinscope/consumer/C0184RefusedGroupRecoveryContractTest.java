package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.common.util.concurrent.ForwardingListenableFuture;
import com.google.common.util.concurrent.MoreExecutors;
import com.google.common.util.concurrent.SettableFuture;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.ParRuntimeStats.Kind;
import io.github.monadrome.parallelinscope.ScopeLifecycleMetrics.Path;
import io.github.monadrome.parallelinscope.ScopeLifecycleMetrics.Stage;
import io.github.monadrome.parallelinscope.ScopeLifecycleMetrics.WaitOutcome;
import io.github.monadrome.parallelinscope.TaskKey;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0184")
class C0184RefusedGroupRecoveryContractTest {
    @Test
    void preservesRefusalAndCountsMultipleCancellationFailuresOnce() {
        class Source extends ForwardingListenableFuture.SimpleForwardingListenableFuture<Integer> {
            boolean interruptRequested;

            Source(SettableFuture<Integer> delegate) {
                super(delegate);
            }

            @Override
            public boolean cancel(boolean mayInterruptIfRunning) {
                interruptRequested |= mayInterruptIfRunning;
                super.cancel(mayInterruptIfRunning);
                throw new IllegalArgumentException("cancel failed");
            }
        }
        var first = SettableFuture.<Integer>create();
        var second = SettableFuture.<Integer>create();
        var service = MoreExecutors.newDirectExecutorService();
        var id = ParId.of("inline");
        try (var runtime = ParRuntime.builder()
                .register(id, service)
                .recordScopeLifecycleMetrics()
                .build()) {
            var a = new Source(first);
            var b = new Source(second);
            var counts = runtime.scopeLifecycleMetrics().scope(Kind.GROUP);
            var group = runtime.group("adopted", Duration.ofSeconds(30))
                    .adopt(TaskKey.<Integer>named("first"), a)
                    .adopt(TaskKey.<Integer>named("second"), b);
            runtime.close();
            assertEquals(0L, counts.started());
            assertThrows(IllegalStateException.class, group::runAll);
            for (var source : List.of(a, b)) {
                assertTrue(source.interruptRequested);
                assertTrue(source.isCancelled());
            }
            assertEquals(1L, counts.started());
            assertThrows(IllegalStateException.class, group::runAll);
            assertEquals(1L, counts.started());
            assertEquals(0L, counts.delivered());
            assertEquals(0L, runtime.stats().completedScopes());
            assertEquals(1L, counts.cleanupAttempts());
            assertEquals(1L, counts.cleanupFailures());
            for (var stage : Stage.values()) {
                long expected = stage == Stage.ADMISSION ? 1L : 0L;
                assertEquals(expected, counts.undelivered(stage), stage.name());
                assertEquals(expected, counts.undeliveredDuration(stage).count(), stage.name());
            }
            for (var path : Path.values()) {
                for (var outcome : WaitOutcome.values()) {
                    assertEquals(0L, counts.cleanupWaits(path, outcome));
                }
            }
        } finally {
            first.cancel(true);
            second.cancel(true);
            service.shutdownNow();
        }
    }
}

package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.common.util.concurrent.MoreExecutors;
import com.google.common.util.concurrent.SettableFuture;
import io.github.monadrome.parallelinscope.Checkpoints;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.ParRuntimeStats.Kind;
import io.github.monadrome.parallelinscope.ScopeLifecycleMetrics.Stage;
import io.github.monadrome.parallelinscope.TaskBatchResult;
import io.github.monadrome.parallelinscope.TaskKey;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0187")
class C0187NestedAbortDeliveryContractTest {
    @Test
    void synchronousNestedAbortFailureLeavesBothCancellationsDelivered() {
        ParId outer = ParId.of("outer");
        ParId inner = ParId.of("inner");
        ExecutorService members = MoreExecutors.newDirectExecutorService();
        ExecutorService mappers = MoreExecutors.newDirectExecutorService();
        SettableFuture<Boolean> request = SettableFuture.create();
        AtomicReference<TaskBatchResult<Integer>> nested = new AtomicReference<>();
        AtomicReference<Thread> cancelling = new AtomicReference<>();
        AtomicReference<Thread> abortThread = new AtomicReference<>();
        AtomicInteger aborts = new AtomicInteger();
        AtomicBoolean completed = new AtomicBoolean();
        AtomicBoolean abortedDuringSet = new AtomicBoolean();
        try (ParRuntime runtime = ParRuntime.builder()
                .register(outer, members)
                .register(inner, mappers)
                .recordScopeLifecycleMetrics()
                .build()) {
            var group = runtime.group("parent", Duration.ofMinutes(1))
                    .cancelOn(request)
                    .par(TaskKey.<Integer>named("member"), runtime.par(outer), () -> {
                        nested.set(runtime.par(inner)
                                .batchInheriting("child")
                                .map(List.of(1), value -> {
                                    try (var registration = Checkpoints.onCancellation(() -> {
                                        abortThread.set(Thread.currentThread());
                                        aborts.incrementAndGet();
                                        throw new IllegalStateException("nested abort");
                                    })) {
                                        cancelling.set(Thread.currentThread());
                                        completed.set(request.set(true));
                                        abortedDuringSet.set(aborts.get() == 1);
                                        Checkpoints.checkpoint();
                                        return value;
                                    }
                                })
                                .runAll());
                        return 1;
                    })
                    .runAll();

            assertTrue(completed.get());
            assertFalse(request.isCancelled());
            assertTrue(abortedDuringSet.get());
            assertEquals(1, aborts.get());
            assertSame(cancelling.get(), abortThread.get());
            assertNotNull(nested.get());
            assertFalse(nested.get().termination().successful());
            assertFalse(group.termination().successful());
            assertEquals(2L, runtime.stats().completedScopes());
            assertEquals(2L, runtime.stats().cancelledScopes());
            for (Kind kind : List.of(Kind.GROUP, Kind.BATCH)) {
                var counts = runtime.scopeLifecycleMetrics().scope(kind);
                assertEquals(1L, counts.started(), kind.name());
                assertEquals(1L, counts.delivered(), kind.name());
                assertEquals(0L, counts.cleanupAttempts(), kind.name());
                assertEquals(0L, counts.cleanupFailures(), kind.name());
                for (Stage stage : Stage.values()) {
                    assertEquals(0L, counts.undelivered(stage), kind + " " + stage);
                    assertEquals(0L, counts.undeliveredDuration(stage).count(), kind + " " + stage);
                }
            }
        } finally {
            members.shutdownNow();
            mappers.shutdownNow();
        }
    }
}

package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.common.util.concurrent.SettableFuture;
import com.google.common.util.concurrent.Uninterruptibles;
import io.github.monadrome.parallelinscope.CancellationReason;
import io.github.monadrome.parallelinscope.Par;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.ScopeTermination;
import io.github.monadrome.parallelinscope.TaskBatchResult;
import io.github.monadrome.parallelinscope.TaskTermination;
import java.time.Duration;
import java.util.Collections;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0169")
class C0169SelfCancelledBatchSnapshotContractTest {
    @Test
    public void zeroGraceFreezesOutstandingExecutionAndMissingObservation() throws Exception {
        ExecutorService pool = Executors.newSingleThreadExecutor();
        ExecutorService caller = Executors.newSingleThreadExecutor();
        ParRuntime runtime =
                ParRuntime.builder().register(ParId.of("main"), pool).build();
        CountDownLatch release = new CountDownLatch(1);
        try {
            Par par = runtime.par(ParId.of("main"));
            SettableFuture<Object> signal = SettableFuture.create();
            CountDownLatch started = new CountDownLatch(1);
            CountDownLatch exited = new CountDownLatch(1);
            TaskBatchResult<String> frozen = caller.submit(() -> par.batch("bounded", Duration.ofSeconds(30))
                            .cancelOn(signal)
                            .closeGrace(Duration.ZERO)
                            .map(Collections.singletonList("work"), ignored -> {
                                started.countDown();
                                signal.set(null);
                                try {
                                    if (!Uninterruptibles.awaitUninterruptibly(release, 30, TimeUnit.SECONDS))
                                        throw new AssertionError("worker release timed out");
                                    return "late";
                                } finally {
                                    exited.countDown();
                                }
                            })
                            .runAll())
                    .get(10, TimeUnit.SECONDS);
            assertEquals(0L, started.getCount());
            assertEquals(1L, exited.getCount());
            assertEquals(ScopeTermination.Kind.CANCELLED, frozen.termination().kind());
            assertEquals(
                    CancellationReason.Kind.CANCELLED_BY_CALLER,
                    frozen.termination().cancellationReason().kind());
            assertEquals(
                    TaskTermination.Kind.CANCELLED,
                    frozen.results().get(0).termination().kind());
            assertEquals(
                    CancellationReason.Kind.CANCELLED_BY_PARENT_SCOPE,
                    frozen.results().get(0).cancellationReason().kind());
            assertFalse(frozen.executionExitConfirmed());
            assertEquals(1, frozen.unexitedExecutions().size());
            assertEquals(
                    Integer.valueOf(1),
                    frozen.unexitedExecutions().values().iterator().next());
            assertEquals(1, frozen.completions().size());
            assertNull(frozen.completions().get(0));
            release.countDown();
            assertTrue(exited.await(10, TimeUnit.SECONDS));
            runtime.close();
            assertTrue(runtime.awaitQuiescence(Duration.ofSeconds(10)));
            assertNull(frozen.completions().get(0));
            assertFalse(frozen.executionExitConfirmed());
            assertEquals(1, frozen.unexitedExecutions().size());
            assertEquals(
                    TaskTermination.Kind.CANCELLED,
                    frozen.results().get(0).termination().kind());
        } finally {
            release.countDown();
            try {
                runtime.close();
            } finally {
                caller.shutdownNow();
                pool.shutdownNow();
            }
        }
    }
}

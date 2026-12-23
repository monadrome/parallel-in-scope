package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.common.util.concurrent.SettableFuture;
import com.google.common.util.concurrent.Uninterruptibles;
import io.github.monadrome.parallelinscope.CancellationReason;
import io.github.monadrome.parallelinscope.ImmediateResult;
import io.github.monadrome.parallelinscope.Par;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.TaskGroupResult;
import io.github.monadrome.parallelinscope.TaskKey;
import io.github.monadrome.parallelinscope.TaskTermination;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0130")
class C0130ZeroGraceGroupReturnContractTest {
    // CONTRACT-TDD-004: C-0204 and C-0205
    @Test
    void cancellationReturnsBeforeHeldWorkerExitsAndFreezesObservations() throws Exception {
        ExecutorService workerPool = Executors.newFixedThreadPool(1);
        ExecutorService callerPool = Executors.newFixedThreadPool(1);
        ParRuntime runtime = ParRuntime.builder()
                .register(ParId.of("held-worker"), workerPool)
                .build();
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        SettableFuture<Void> cancel = SettableFuture.create();
        Future<TaskGroupResult<Void>> caller = null;
        boolean runtimeClosed = false;
        try {
            Par par = runtime.par(ParId.of("held-worker"));
            TaskKey<String> workerKey = TaskKey.named("worker");

            caller = callerPool.submit(() -> runtime.group("external-cancellation", Duration.ofMinutes(2))
                    .closeGrace(Duration.ZERO)
                    .cancelOn(cancel)
                    .par(workerKey, par, () -> {
                        started.countDown();
                        if (!Uninterruptibles.awaitUninterruptibly(release, 2, TimeUnit.MINUTES)) {
                            throw new AssertionError("release gate timed out");
                        }
                        return "physically-finished";
                    })
                    .runAll());

            assertTrue(started.await(5, TimeUnit.SECONDS));
            assertTrue(cancel.set(null));
            TaskGroupResult<Void> result = caller.get(10, TimeUnit.SECONDS);

            assertEquals(1L, release.getCount());
            assertFalse(result.termination().successful());
            assertEquals(
                    CancellationReason.Kind.CANCELLED_BY_CALLER,
                    result.termination().cancellationReason().kind());

            ImmediateResult<?> logicalWorker = result.results().get(workerKey.name());
            assertNotNull(logicalWorker);
            assertEquals(
                    TaskTermination.Kind.CANCELLED, logicalWorker.termination().kind());
            assertEquals(
                    CancellationReason.Kind.CANCELLED_BY_PARENT_SCOPE,
                    logicalWorker.cancellationReason().kind());
            assertFalse(result.members().containsKey(workerKey.name()));
            assertEquals(Integer.valueOf(1), result.unexitedExecutions().get(workerKey.name()));
            assertFalse(result.executionExitConfirmed());

            release.countDown();
            runtime.close();
            runtimeClosed = true;
            assertTrue(runtime.awaitQuiescence(Duration.ofSeconds(10)));

            assertEquals(
                    CancellationReason.Kind.CANCELLED_BY_CALLER,
                    result.termination().cancellationReason().kind());
            ImmediateResult<?> frozenWorker = result.results().get(workerKey.name());
            assertNotNull(frozenWorker);
            assertEquals(
                    TaskTermination.Kind.CANCELLED, frozenWorker.termination().kind());
            assertEquals(
                    CancellationReason.Kind.CANCELLED_BY_PARENT_SCOPE,
                    frozenWorker.cancellationReason().kind());
            assertFalse(result.members().containsKey(workerKey.name()));
            assertEquals(Integer.valueOf(1), result.unexitedExecutions().get(workerKey.name()));
            assertFalse(result.executionExitConfirmed());
        } finally {
            release.countDown();
            if (caller != null) {
                caller.cancel(true);
            }
            if (!runtimeClosed) {
                runtime.close();
            }
            callerPool.shutdownNow();
            workerPool.shutdownNow();
        }
    }
}

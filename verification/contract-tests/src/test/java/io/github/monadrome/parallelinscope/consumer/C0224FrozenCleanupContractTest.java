package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.common.util.concurrent.SettableFuture;
import com.google.common.util.concurrent.Uninterruptibles;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.ScopeContext;
import io.github.monadrome.parallelinscope.ScopeLocal;
import io.github.monadrome.parallelinscope.TaskBatchResult;
import java.time.Duration;
import java.util.Collections;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0224")
class C0224FrozenCleanupContractTest {
    @Test
    void freezesExitStateAndRevokesLiveAccessAfterCleanup() throws Exception {
        ExecutorService worker = Executors.newSingleThreadExecutor();
        ExecutorService caller = Executors.newSingleThreadExecutor();
        ParId id = ParId.of("worker");
        ScopeLocal<Object> key = ScopeLocal.named("resource");
        Object value = new Object();
        SettableFuture<Void> signal = SettableFuture.create();
        CountDownLatch captured = new CountDownLatch(1);
        CountDownLatch inspect = new CountDownLatch(1);
        AtomicReference<ScopeContext> saved = new AtomicReference<>();
        AtomicReference<Throwable> problem = new AtomicReference<>();
        AtomicBoolean revoked = new AtomicBoolean();
        try (ParRuntime runtime = ParRuntime.builder().register(id, worker).build()) {
            Future<TaskBatchResult<Integer>> call = caller.submit(() -> runtime.par(id)
                    .batch("held", Duration.ofSeconds(20))
                    .binding(key, value)
                    .revokeBindingsOnClose()
                    .closeGrace(Duration.ZERO)
                    .cancelOn(signal)
                    .map(Collections.singletonList(1), x -> {
                        try {
                            saved.set(ScopeContext.capture());
                            captured.countDown();
                            if (!Uninterruptibles.awaitUninterruptibly(inspect, 12, TimeUnit.SECONDS)) {
                                throw new AssertionError("Cleanup gate timed out");
                            }
                            try {
                                key.get();
                            } catch (IllegalStateException expected) {
                                revoked.set(true);
                            }
                        } catch (Throwable failure) {
                            problem.set(failure);
                        }
                        return x;
                    })
                    .runAll());
            try {
                assertTrue(captured.await(5, TimeUnit.SECONDS));
                signal.set(null);
                TaskBatchResult<Integer> result = call.get(5, TimeUnit.SECONDS);
                assertFalse(result.executionExitConfirmed());
                assertEquals(Collections.singletonMap("held", 1), result.unexitedExecutions());
                assertEquals(1, result.completions().size());
                assertNull(result.completions().get(0));
                assertSame(value, saved.get().get(key));
                runtime.close();
                assertFalse(runtime.awaitQuiescence(Duration.ZERO));
                inspect.countDown();
                assertTrue(runtime.awaitQuiescence(Duration.ofSeconds(5)));
                if (problem.get() != null) throw new AssertionError(problem.get());
                assertTrue(revoked.get());
                assertSame(value, saved.get().get(key));
                assertFalse(result.executionExitConfirmed());
                assertEquals(Collections.singletonMap("held", 1), result.unexitedExecutions());
                assertNull(result.completions().get(0));
            } finally {
                inspect.countDown();
                signal.set(null);
            }
        } finally {
            inspect.countDown();
            caller.shutdownNow();
            worker.shutdownNow();
            boolean callerDone = caller.awaitTermination(5, TimeUnit.SECONDS);
            boolean workerDone = worker.awaitTermination(5, TimeUnit.SECONDS);
            assertTrue(callerDone && workerDone);
            if (problem.get() != null) throw new AssertionError(problem.get());
        }
    }
}

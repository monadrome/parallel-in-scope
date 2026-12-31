// CONTRACT-TDD-020 | C-10 | Zero-grace close revokes owned grants before a live task exits.
package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.common.util.concurrent.SettableFuture;
import com.google.common.util.concurrent.Uninterruptibles;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.ScopeContext;
import io.github.monadrome.parallelinscope.ScopeLocal;
import io.github.monadrome.parallelinscope.TaskGroupResult;
import io.github.monadrome.parallelinscope.TaskKey;
import io.github.monadrome.parallelinscope.TaskOptions;
import java.time.Duration;
import java.util.Collections;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0240")
class C0240LiveBindingRevocationContractTest {
    @Test
    void liveExecutionLosesOwnedBindingsButKeepsCapturedSnapshot() throws Exception {
        ExecutorService worker = Executors.newSingleThreadExecutor();
        ExecutorService caller = Executors.newSingleThreadExecutor();
        SettableFuture<Void> signal = SettableFuture.create();
        CountDownLatch inspectAfterReturn = new CountDownLatch(1);
        CompletableFuture<Void> ready = new CompletableFuture<>();
        CompletableFuture<Void> inspected = new CompletableFuture<>();
        ScopeLocal<Object> groupKey = ScopeLocal.named("group-input");
        ScopeLocal<Object> taskKey = ScopeLocal.named("task-input");
        Object groupValue = new Object();
        Object taskValue = new Object();
        ParId id = ParId.of("worker");
        TaskKey<Void> member = TaskKey.named("reader");

        try (ParRuntime runtime = ParRuntime.builder().register(id, worker).build()) {
            Future<TaskGroupResult<Void>> invocation = caller.submit(() -> runtime.group(
                            "bindings", Duration.ofSeconds(30))
                    .binding(groupKey, groupValue)
                    .revokeBindingsOnClose()
                    .closeGrace(Duration.ZERO)
                    .cancelOn(signal)
                    .par(member, runtime.par(id), TaskOptions.inheritTimeout().binding(taskKey, taskValue), () -> {
                        try {
                            assertSame(groupValue, groupKey.get());
                            assertSame(taskValue, taskKey.get());
                            ScopeContext saved = ScopeContext.capture();
                            ready.complete(null);
                            if (!Uninterruptibles.awaitUninterruptibly(inspectAfterReturn, 15, TimeUnit.SECONDS)) {
                                throw new AssertionError("Inspection gate expired");
                            }
                            assertThrows(IllegalStateException.class, groupKey::get);
                            assertThrows(IllegalStateException.class, taskKey::find);
                            assertSame(groupValue, saved.get(groupKey));
                            assertSame(taskValue, saved.get(taskKey));
                            inspected.complete(null);
                        } catch (Throwable failure) {
                            ready.completeExceptionally(failure);
                            inspected.completeExceptionally(failure);
                        }
                        return null;
                    })
                    .runAll());

            ready.get(5, TimeUnit.SECONDS);
            assertTrue(signal.set(null));
            TaskGroupResult<Void> result = invocation.get(5, TimeUnit.SECONDS);
            assertFalse(result.executionExitConfirmed());
            assertEquals(Collections.singletonMap(member.name(), 1), result.unexitedExecutions());
            assertFalse(result.members().containsKey(member.name()));
            inspectAfterReturn.countDown();
            inspected.get(5, TimeUnit.SECONDS);
            runtime.close();
            assertTrue(runtime.awaitQuiescence(Duration.ofSeconds(5)));
            assertFalse(result.executionExitConfirmed());
            assertFalse(result.members().containsKey(member.name()));
        } finally {
            inspectAfterReturn.countDown();
            signal.set(null);
            worker.shutdownNow();
            caller.shutdownNow();
            assertTrue(worker.awaitTermination(5, TimeUnit.SECONDS));
            assertTrue(caller.awaitTermination(5, TimeUnit.SECONDS));
        }
    }
}

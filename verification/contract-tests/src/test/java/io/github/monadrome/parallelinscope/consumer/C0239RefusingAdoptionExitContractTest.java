// CONTRACT-TDD-019 | C-10 | A refusing adoption separates frozen results from runtime drain.
package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.common.util.concurrent.ForwardingListenableFuture;
import com.google.common.util.concurrent.MoreExecutors;
import com.google.common.util.concurrent.SettableFuture;
import io.github.monadrome.parallelinscope.CancellationReason;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.TaskGroupResult;
import io.github.monadrome.parallelinscope.TaskKey;
import java.time.Duration;
import java.util.Collections;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0239")
class C0239RefusingAdoptionExitContractTest {
    @Test
    void sourceSettlementDrainsRuntimeWithoutRewritingFrozenExit() throws Exception {
        ExecutorService borrowed = MoreExecutors.newDirectExecutorService();
        ExecutorService caller = Executors.newSingleThreadExecutor();
        SettableFuture<Integer> source = SettableFuture.create();
        SettableFuture<Void> signal = SettableFuture.create();
        CountDownLatch connected = new CountDownLatch(1);
        CompletableFuture<Boolean> attempted = new CompletableFuture<>();
        ForwardingListenableFuture<Integer> refusing =
                new ForwardingListenableFuture.SimpleForwardingListenableFuture<Integer>(source) {
                    @Override
                    public void addListener(Runnable listener, Executor executor) {
                        super.addListener(listener, executor);
                        connected.countDown();
                    }

                    @Override
                    public boolean cancel(boolean interrupt) {
                        attempted.complete(interrupt);
                        return false;
                    }
                };
        ParId id = ParId.of("borrowed");
        TaskKey<Integer> adopted = TaskKey.named("external");

        try (ParRuntime runtime = ParRuntime.builder().register(id, borrowed).build()) {
            Future<TaskGroupResult<Void>> invocation =
                    caller.submit(() -> runtime.group("adoption", Duration.ofSeconds(30))
                            .cancelOn(signal)
                            .closeGrace(Duration.ZERO)
                            .adopt(adopted, refusing)
                            .runAll());

            assertTrue(connected.await(5, TimeUnit.SECONDS));
            assertTrue(signal.set(null));
            assertTrue(attempted.get(5, TimeUnit.SECONDS));
            TaskGroupResult<Void> result = invocation.get(5, TimeUnit.SECONDS);
            assertFalse(source.isDone());
            assertEquals(
                    CancellationReason.Kind.CANCELLED_BY_PARENT_SCOPE,
                    result.resultOf(adopted).cancellationReason().kind());
            assertFalse(result.executionExitConfirmed());
            assertEquals(Collections.singletonMap(adopted.name(), 1), result.unexitedExecutions());
            assertFalse(result.members().containsKey(adopted.name()));

            runtime.close();
            assertFalse(runtime.awaitQuiescence(Duration.ZERO));
            assertFalse(borrowed.isShutdown());
            assertTrue(source.set(99));
            assertTrue(runtime.awaitQuiescence(Duration.ofSeconds(5)));
            assertFalse(result.executionExitConfirmed());
            assertEquals(Collections.singletonMap(adopted.name(), 1), result.unexitedExecutions());
            assertFalse(result.members().containsKey(adopted.name()));
            assertEquals(
                    CancellationReason.Kind.CANCELLED_BY_PARENT_SCOPE,
                    result.resultOf(adopted).cancellationReason().kind());
        } finally {
            source.set(0);
            signal.set(null);
            borrowed.shutdownNow();
            caller.shutdownNow();
            assertTrue(caller.awaitTermination(5, TimeUnit.SECONDS));
        }
    }
}

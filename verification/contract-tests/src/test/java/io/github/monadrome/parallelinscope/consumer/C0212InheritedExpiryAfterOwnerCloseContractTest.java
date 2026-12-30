package io.github.monadrome.parallelinscope.consumer;

import static io.github.monadrome.parallelinscope.CancellationReason.Kind.DEADLINE_EXCEEDED;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.common.util.concurrent.ForwardingListenableFuture.SimpleForwardingListenableFuture;
import com.google.common.util.concurrent.SettableFuture;
import io.github.monadrome.parallelinscope.Checkpoints;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.TaskGroupResult;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0212")
class C0212InheritedExpiryAfterOwnerCloseContractTest extends DeadlineScopeFixture {
    @Test
    void closingTheOwningRuntimePreservesInheritedExpiryInAForeignRuntime() throws Exception {
        SettableFuture<Integer> source = SettableFuture.create();
        CountDownLatch attached = new CountDownLatch(1);
        SimpleForwardingListenableFuture<Integer> observed = new SimpleForwardingListenableFuture<Integer>(source) {
            @Override
            public void addListener(Runnable listener, Executor executor) {
                super.addListener(listener, executor);
                attached.countDown();
            }
        };
        AtomicReference<TaskGroupResult<Void>> nested = new AtomicReference<>();
        try (ParRuntime other = ParRuntime.builder().register(DIRECT, direct).build()) {
            Future<TaskGroupResult<Void>> enclosing = workers.submit(() -> runtime.group("owner", Duration.ofSeconds(1))
                    .closeGrace(GUARD)
                    .par(FIRST, runtime.par(WORKER), () -> {
                        nested.set(other.groupInheriting("foreign")
                                .adopt(SECOND, observed)
                                .runAll());
                        Checkpoints.checkpoint();
                        return 1;
                    })
                    .runAll());
            assertTrue(attached.await(6, SECONDS));
            runtime.close();
            runtime.close();
            assertFalse(workers.isShutdown());
            TaskGroupResult<Void> parent = bounded(enclosing);
            cancelled(parent.termination(), DEADLINE_EXCEEDED);
            assertNotNull(nested.get());
            assertEquals(parent.deadlineNanos(), nested.get().deadlineNanos());
            cancelled(nested.get().termination(), DEADLINE_EXCEEDED);
            cancelled(nested.get().resultOf(SECOND), DEADLINE_EXCEEDED);
            assertTrue(source.isCancelled());
            assertTrue(runtime.awaitQuiescence(GUARD));
            assertTrue(other.group("still-open", LONG).runAll().termination().successful());
        } finally {
            source.cancel(true);
        }
    }
}

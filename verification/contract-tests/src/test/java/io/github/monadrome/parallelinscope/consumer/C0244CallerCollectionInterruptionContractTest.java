// CONTRACT-TDD-023 | C-07 | Interrupting the synchronous collector leaves the adopted operation live.
package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.common.util.concurrent.ForwardingListenableFuture;
import com.google.common.util.concurrent.MoreExecutors;
import com.google.common.util.concurrent.SettableFuture;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.TaskGroupResult;
import io.github.monadrome.parallelinscope.TaskKey;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0244")
class C0244CallerCollectionInterruptionContractTest {
    @Test
    void interruptedCallerCollectsTheOriginalSuccessAndRetainsItsFlag() throws Exception {
        ExecutorService caller = Executors.newSingleThreadExecutor();
        ExecutorService direct = MoreExecutors.newDirectExecutorService();
        SettableFuture<Integer> source = SettableFuture.create();
        CountDownLatch connected = new CountDownLatch(1);
        AtomicReference<Thread> collector = new AtomicReference<>();
        AtomicBoolean flagAtReturn = new AtomicBoolean();
        AtomicBoolean cancellationAttempt = new AtomicBoolean();
        ForwardingListenableFuture<Integer> watched =
                new ForwardingListenableFuture.SimpleForwardingListenableFuture<Integer>(source) {
                    @Override
                    public void addListener(Runnable listener, Executor executor) {
                        super.addListener(listener, executor);
                        connected.countDown();
                    }

                    @Override
                    public boolean cancel(boolean interrupt) {
                        cancellationAttempt.set(true);
                        return super.cancel(interrupt);
                    }
                };
        TaskKey<Integer> key = TaskKey.named("pending");

        try (ParRuntime runtime =
                ParRuntime.builder().register(ParId.of("inline"), direct).build()) {
            Future<TaskGroupResult<Void>> run = caller.submit(() -> {
                collector.set(Thread.currentThread());
                try {
                    TaskGroupResult<Void> result = runtime.group("collection", Duration.ofSeconds(10))
                            .adopt(key, watched)
                            .runAll();
                    flagAtReturn.set(Thread.currentThread().isInterrupted());
                    return result;
                } finally {
                    Thread.interrupted();
                }
            });

            assertTrue(connected.await(4, TimeUnit.SECONDS));
            assertFalse(source.isDone());
            collector.get().interrupt();
            assertTrue(source.set(23));

            TaskGroupResult<Void> result = run.get(5, TimeUnit.SECONDS);
            assertTrue(flagAtReturn.get());
            assertFalse(cancellationAttempt.get());
            assertTrue(result.termination().successful());
            assertEquals(Integer.valueOf(23), result.valuesOrThrow().valueOf(key));
        } finally {
            source.set(0);
            caller.shutdownNow();
            direct.shutdownNow();
            assertTrue(caller.awaitTermination(12, TimeUnit.SECONDS));
        }
    }
}

package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.common.util.concurrent.ForwardingListenableFuture;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.MoreExecutors;
import com.google.common.util.concurrent.SettableFuture;
import io.github.monadrome.parallelinscope.CancellationReason;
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
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0221")
class C0221AdoptedRefusalContractTest {
    @Test
    void isolatesCancellationFailureAndTracksRefusingSource() throws Exception {
        ExecutorService direct = MoreExecutors.newDirectExecutorService();
        ExecutorService caller = Executors.newSingleThreadExecutor();
        ParId id = ParId.of("direct");
        SettableFuture<Integer> retained = SettableFuture.create();
        SettableFuture<Integer> noisy = SettableFuture.create();
        SettableFuture<Void> request = SettableFuture.create();
        CountDownLatch attached = new CountDownLatch(2);
        AtomicBoolean refusedInterrupt = new AtomicBoolean();
        AtomicBoolean noisyInterrupt = new AtomicBoolean();
        ListenableFuture<Integer> refusing =
                new ForwardingListenableFuture.SimpleForwardingListenableFuture<Integer>(retained) {
                    @Override
                    public void addListener(Runnable listener, Executor executor) {
                        super.addListener(listener, executor);
                        attached.countDown();
                    }

                    @Override
                    public boolean cancel(boolean interrupt) {
                        refusedInterrupt.set(interrupt);
                        return false;
                    }
                };
        ListenableFuture<Integer> throwing =
                new ForwardingListenableFuture.SimpleForwardingListenableFuture<Integer>(noisy) {
                    @Override
                    public void addListener(Runnable listener, Executor executor) {
                        super.addListener(listener, executor);
                        attached.countDown();
                    }

                    @Override
                    public boolean cancel(boolean interrupt) {
                        noisyInterrupt.set(interrupt);
                        boolean changed = super.cancel(interrupt);
                        if (changed) throw new IllegalStateException("external cancellation cleanup");
                        return false;
                    }
                };
        try (ParRuntime runtime = ParRuntime.builder().register(id, direct).build()) {
            Future<TaskGroupResult<Void>> call = caller.submit(() -> runtime.group("owned", Duration.ofSeconds(15))
                    .closeGrace(Duration.ZERO)
                    .cancelOn(request)
                    .adopt(TaskKey.<Integer>named("noisy"), throwing)
                    .adopt(TaskKey.<Integer>named("retained"), refusing)
                    .runAll());
            try {
                assertTrue(attached.await(5, TimeUnit.SECONDS));
                request.set(null);
                TaskGroupResult<Void> result = call.get(5, TimeUnit.SECONDS);
                assertTrue(refusedInterrupt.get());
                assertTrue(noisyInterrupt.get());
                assertTrue(noisy.isCancelled());
                assertFalse(retained.isDone());
                assertEquals(
                        CancellationReason.Kind.CANCELLED_BY_CALLER,
                        result.termination().cancellationReason().kind());
                assertFalse(result.executionExitConfirmed());
                assertEquals(Integer.valueOf(1), result.unexitedExecutions().get("retained"));
                runtime.close();
                assertFalse(runtime.awaitQuiescence(Duration.ZERO));
                assertTrue(retained.set(9));
                assertTrue(runtime.awaitQuiescence(Duration.ofSeconds(5)));
                assertFalse(result.executionExitConfirmed());
                assertEquals(Integer.valueOf(1), result.unexitedExecutions().get("retained"));
            } finally {
                retained.set(9);
                noisy.set(0);
                request.set(null);
            }
        } finally {
            retained.set(9);
            noisy.set(0);
            caller.shutdownNow();
            direct.shutdownNow();
            assertTrue(caller.awaitTermination(5, TimeUnit.SECONDS));
        }
    }
}

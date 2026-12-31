package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.common.util.concurrent.ForwardingListenableFuture;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.MoreExecutors;
import com.google.common.util.concurrent.SettableFuture;
import io.github.monadrome.parallelinscope.CancellationReason;
import io.github.monadrome.parallelinscope.JoinPolicy;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.ScopeTermination;
import io.github.monadrome.parallelinscope.TaskGroupResult;
import io.github.monadrome.parallelinscope.TaskKey;
import java.time.Duration;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0225")
class C0225FailurePrecedenceContractTest {
    @Test
    void selectsFirstDeclaredFailureDespiteReverseSettlementAndCancellation() throws Exception {
        ExecutorService direct = MoreExecutors.newDirectExecutorService();
        ExecutorService caller = Executors.newSingleThreadExecutor();
        ParId id = ParId.of("direct");
        SettableFuture<Integer> first = SettableFuture.create();
        SettableFuture<Integer> second = SettableFuture.create();
        SettableFuture<Integer> cancelled = SettableFuture.create();
        CountDownLatch connected = new CountDownLatch(3);
        Exception primary = new Exception("first declared failure");
        IllegalArgumentException earlier = new IllegalArgumentException("first completed failure");
        TaskKey<Integer> absent = TaskKey.named("cancelled");
        TaskKey<Integer> a = TaskKey.named("first");
        TaskKey<Integer> b = TaskKey.named("second");
        try (ParRuntime runtime = ParRuntime.builder().register(id, direct).build()) {
            Future<TaskGroupResult<Void>> call = caller.submit(() -> runtime.group("order", Duration.ofSeconds(15))
                    .joinPolicy(JoinPolicy.AWAIT_ALL)
                    .adopt(absent, observe(cancelled, connected))
                    .adopt(a, observe(first, connected))
                    .adopt(b, observe(second, connected))
                    .runAll());
            try {
                assertTrue(connected.await(5, TimeUnit.SECONDS));
                assertTrue(cancelled.cancel(false));
                assertTrue(second.setException(earlier));
                assertTrue(first.setException(primary));
                TaskGroupResult<Void> result = call.get(5, TimeUnit.SECONDS);
                assertEquals(ScopeTermination.Kind.FAILED, result.termination().kind());
                assertSame(primary, result.termination().failure());
                assertEquals("first", result.failedTaskName());
                assertSame(primary, result.failedTaskResult().get().throwable());
                assertSame(earlier, result.resultOf(b).throwable());
                assertEquals(
                        CancellationReason.Kind.CANCELLED_BY_CALLER,
                        result.resultOf(absent).cancellationReason().kind());
                assertSame(
                        primary,
                        assertThrows(CompletionException.class, result::valuesOrThrow)
                                .getCause());
            } finally {
                first.set(0);
                second.set(0);
                cancelled.set(0);
            }
        } finally {
            first.set(0);
            second.set(0);
            cancelled.set(0);
            caller.shutdownNow();
            direct.shutdownNow();
            assertTrue(caller.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    private static ListenableFuture<Integer> observe(SettableFuture<Integer> source, CountDownLatch connected) {
        return new ForwardingListenableFuture.SimpleForwardingListenableFuture<Integer>(source) {
            @Override
            public void addListener(Runnable listener, Executor executor) {
                super.addListener(listener, executor);
                connected.countDown();
            }
        };
    }
}

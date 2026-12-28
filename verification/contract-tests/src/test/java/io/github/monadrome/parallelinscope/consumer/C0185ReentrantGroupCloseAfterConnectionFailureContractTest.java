package io.github.monadrome.parallelinscope.consumer;

import com.google.common.util.concurrent.ForwardingListenableFuture;
import com.google.common.util.concurrent.MoreExecutors;
import com.google.common.util.concurrent.SettableFuture;
import io.github.monadrome.parallelinscope.JoinPolicy;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.ParRuntimeStats;
import io.github.monadrome.parallelinscope.ScopeLifecycleMetrics;
import io.github.monadrome.parallelinscope.TaskKey;
import java.time.Duration;
import java.util.concurrent.Executor;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0185")
class C0185ReentrantGroupCloseAfterConnectionFailureContractTest {
    @Test
    void closeDuringHandoffPreservesLaterMembersWithoutExceptionalRecovery() throws Exception {
        FutureTask<Void> caller = new FutureTask<>(() -> {
            var executor = MoreExecutors.newDirectExecutorService();
            var id = ParId.of("direct");
            var rejected = SettableFuture.<Integer>create();
            var pending = SettableFuture.<Integer>create();
            try (var runtime = ParRuntime.builder()
                    .register(id, executor)
                    .recordScopeLifecycleMetrics()
                    .build()) {
                var interruptRequested = new AtomicBoolean();
                var closedDuringRegistration = new AtomicBoolean();
                var quiescentDuringRegistration = new AtomicBoolean(true);
                var first = new ForwardingListenableFuture.SimpleForwardingListenableFuture<Integer>(rejected) {
                    @Override
                    public void addListener(Runnable listener, Executor callback) {
                        throw new RejectedExecutionException("connection");
                    }

                    @Override
                    public boolean cancel(boolean interrupt) {
                        if (interrupt) interruptRequested.set(true);
                        super.cancel(interrupt);
                        throw new IllegalStateException("connection cancellation");
                    }
                };
                var second = new ForwardingListenableFuture.SimpleForwardingListenableFuture<Integer>(pending) {
                    @Override
                    public void addListener(Runnable listener, Executor callback) {
                        runtime.close();
                        closedDuringRegistration.set(runtime.closed());
                        try {
                            quiescentDuringRegistration.set(runtime.awaitQuiescence(Duration.ofMillis(1)));
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            throw new AssertionError(e);
                        }
                        super.addListener(listener, callback);
                        pending.set(2);
                    }
                };
                var bad = TaskKey.<Integer>named("rejected");
                var closing = TaskKey.<Integer>named("closing");
                var last = TaskKey.<Integer>named("last");
                var result = runtime.group("closeDuringHandoff", Duration.ofSeconds(10))
                        .joinPolicy(JoinPolicy.AWAIT_ALL)
                        .adopt(bad, first)
                        .adopt(closing, second)
                        .par(last, runtime.par(id), () -> 3)
                        .runAll();
                Assertions.assertTrue(interruptRequested.get());
                Assertions.assertFalse(result.resultOf(bad).successful());
                Assertions.assertTrue(closedDuringRegistration.get());
                Assertions.assertFalse(quiescentDuringRegistration.get());
                Assertions.assertEquals(
                        Integer.valueOf(2), result.resultOf(closing).valueOrThrow());
                Assertions.assertEquals(
                        Integer.valueOf(3), result.resultOf(last).valueOrThrow());
                Assertions.assertFalse(executor.isShutdown());
                var counts = runtime.scopeLifecycleMetrics().scope(ParRuntimeStats.Kind.GROUP);
                Assertions.assertEquals(1L, counts.delivered());
                Assertions.assertEquals(0L, counts.undelivered(ScopeLifecycleMetrics.Stage.STARTUP));
                Assertions.assertEquals(0L, counts.cleanupAttempts());
                Assertions.assertEquals(0L, counts.cleanupFailures());
            } finally {
                rejected.cancel(true);
                pending.cancel(true);
                executor.shutdownNow();
            }
            return null;
        });
        Thread thread = new Thread(caller, "group-close-caller");
        thread.setDaemon(true);
        thread.start();
        try {
            caller.get(15, TimeUnit.SECONDS);
        } finally {
            caller.cancel(true);
            thread.join(1000);
        }
    }
}

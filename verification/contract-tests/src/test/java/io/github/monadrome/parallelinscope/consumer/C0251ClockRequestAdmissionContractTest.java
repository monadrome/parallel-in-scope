package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.common.util.concurrent.ForwardingListenableFuture;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.SettableFuture;
import io.github.monadrome.parallelinscope.CancellationReason;
import io.github.monadrome.parallelinscope.GroupStep;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.TaskGroupResult;
import io.github.monadrome.parallelinscope.TaskKey;
import java.time.Duration;
import java.util.concurrent.Executor;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

// CONTRACT-TDD-104 | C-04 Request and join
@Tag("C-0251")
class C0251ClockRequestAdmissionContractTest {
    @Test
    void signalFailedBetweenDeclarationAndAdmissionPreventsHandoff() throws Exception {
        AtomicInteger handoffs = new AtomicInteger();
        AtomicBoolean subscribed = new AtomicBoolean();
        SettableFuture<Void> signal = SettableFuture.create();
        ListenableFuture<Void> observed =
                new ForwardingListenableFuture.SimpleForwardingListenableFuture<Void>(signal) {
                    @Override
                    public void addListener(Runnable listener, Executor executor) {
                        subscribed.set(true);
                        super.addListener(listener, executor);
                    }
                };
        ThreadPoolExecutor pool =
                new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS, new LinkedBlockingQueue<Runnable>()) {
                    @Override
                    public void execute(Runnable command) {
                        handoffs.incrementAndGet();
                        super.execute(command);
                    }
                };
        ParId id = ParId.of("pool");

        try (ParRuntime runtime = ParRuntime.builder().register(id, pool).build()) {
            GroupStep draft = runtime.group("request", Duration.ofSeconds(15))
                    .cancelOn(observed)
                    .par(TaskKey.<String>named("work"), runtime.par(id), () -> "ran");

            assertFalse(subscribed.get());
            assertTrue(signal.setException(new IllegalStateException("request ended")));
            TaskGroupResult<Void> result = draft.runAll();

            assertEquals(0, handoffs.get());
            assertEquals(
                    CancellationReason.Kind.CANCELLED_BY_CALLER,
                    result.termination().cancellationReason().kind());
            assertEquals(
                    CancellationReason.Kind.CANCELLED_BY_PARENT_SCOPE,
                    result.resultAt(0).cancellationReason().kind());
            assertFalse(signal.isCancelled());
        } finally {
            pool.shutdownNow();
            assertTrue(pool.awaitTermination(3, TimeUnit.SECONDS));
        }
    }
}

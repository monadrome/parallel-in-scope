package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.common.util.concurrent.ForwardingListenableFuture;
import com.google.common.util.concurrent.SettableFuture;
import io.github.monadrome.parallelinscope.CancellationReason;
import io.github.monadrome.parallelinscope.GroupStep;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.TaskGroupResult;
import io.github.monadrome.parallelinscope.TaskKey;
import java.time.Duration;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** CONTRACT-TDD-404 | C-04 | A completed failed request is subscribed before handoff. */
@Tag("C-0259")
class C0259AuditRequestAdmissionContractTest {
    @Test
    void failedSignalCancelsAtAdmission() {
        assertTimeoutPreemptively(Duration.ofSeconds(15), this::exercise);
    }

    private void exercise() throws Exception {
        AtomicInteger handoffs = new AtomicInteger();
        ExecutorService pool = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS, new LinkedBlockingQueue<Runnable>()) {
            @Override
            public void execute(Runnable command) {
                handoffs.incrementAndGet();
                super.execute(command);
            }
        };
        SettableFuture<Void> source = SettableFuture.create();
        assertTrue(source.setException(new IllegalStateException("request")));
        AtomicBoolean subscribed = new AtomicBoolean();
        AtomicBoolean direct = new AtomicBoolean();
        ForwardingListenableFuture<Void> signal =
                new ForwardingListenableFuture.SimpleForwardingListenableFuture<Void>(source) {
                    @Override
                    public void addListener(Runnable listener, Executor executor) {
                        subscribed.set(true);
                        Thread registering = Thread.currentThread();
                        AtomicReference<Thread> delivery = new AtomicReference<>();
                        super.addListener(
                                () -> {
                                    delivery.set(Thread.currentThread());
                                    listener.run();
                                },
                                executor);
                        direct.set(delivery.get() == registering);
                    }
                };
        ParId id = ParId.of("work");
        try (ParRuntime runtime = ParRuntime.builder().register(id, pool).build()) {
            GroupStep draft = runtime.group("request", Duration.ofMinutes(1))
                    .cancelOn(signal)
                    .par(TaskKey.<String>named("member"), runtime.par(id), () -> "unexpected");
            assertFalse(subscribed.get());
            TaskGroupResult<Void> result = draft.runAll();
            assertTrue(subscribed.get());
            assertTrue(direct.get());
            assertEquals(0, handoffs.get());
            assertEquals(
                    CancellationReason.Kind.CANCELLED_BY_CALLER,
                    result.termination().cancellationReason().kind());
            assertEquals(
                    CancellationReason.Kind.CANCELLED_BY_PARENT_SCOPE,
                    result.resultOf("member").cancellationReason().kind());
            assertFalse(source.isCancelled());
        } finally {
            pool.shutdownNow();
            assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS));
        }
    }
}

// CONTRACT-TDD-007 | C-04 | Subscription follows input preparation and precedes executor handoff.
package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.common.util.concurrent.ForwardingListenableFuture;
import com.google.common.util.concurrent.SettableFuture;
import io.github.monadrome.parallelinscope.CancellationReason;
import io.github.monadrome.parallelinscope.MappedBatch;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.TaskBatchResult;
import java.time.Duration;
import java.util.AbstractList;
import java.util.Collections;
import java.util.concurrent.Executor;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0242")
class C0242SignalAdmissionContractTest {
    private static final class Signal extends ForwardingListenableFuture.SimpleForwardingListenableFuture<Void> {
        final SettableFuture<Void> source;
        final AtomicBoolean copied;
        final AtomicBoolean premature = new AtomicBoolean();
        final AtomicInteger subscriptions = new AtomicInteger();

        Signal(SettableFuture<Void> source, AtomicBoolean copied) {
            super(source);
            this.source = source;
            this.copied = copied;
        }

        @Override
        public void addListener(Runnable listener, Executor executor) {
            subscriptions.incrementAndGet();
            if (!copied.get()) {
                premature.set(true);
            }
            source.setException(new IllegalStateException("external request"));
            super.addListener(listener, executor);
        }
    }

    @Test
    void failedSignalAtSubscriptionStopsPreparedWorkBeforeHandoff() throws Exception {
        AtomicBoolean copied = new AtomicBoolean();
        AtomicInteger handoffs = new AtomicInteger();
        AtomicInteger bodies = new AtomicInteger();
        Signal signal = new Signal(SettableFuture.<Void>create(), copied);
        AbstractList<Integer> input = new AbstractList<Integer>() {
            @Override
            public int size() {
                return 1;
            }

            @Override
            public Integer get(int index) {
                if (index != 0) {
                    throw new IndexOutOfBoundsException();
                }
                copied.set(true);
                return 7;
            }
        };
        ThreadPoolExecutor pool =
                new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<Runnable>()) {
                    @Override
                    public void execute(Runnable command) {
                        handoffs.incrementAndGet();
                        super.execute(command);
                    }
                };
        ParId id = ParId.of("pool");

        try (ParRuntime runtime = ParRuntime.builder().register(id, pool).build()) {
            TaskBatchResult<Integer> empty = runtime.par(id)
                    .batch("empty", Duration.ofSeconds(10))
                    .cancelOn(signal)
                    .map(Collections.<Integer>emptyList(), value -> value)
                    .runAll();
            assertTrue(empty.termination().successful());
            assertEquals(0, signal.subscriptions.get());

            MappedBatch<Integer> draft = runtime.par(id)
                    .batch("nonempty", Duration.ofSeconds(10))
                    .cancelOn(signal)
                    .map(input, value -> bodies.incrementAndGet());
            assertFalse(copied.get());
            assertEquals(0, signal.subscriptions.get());
            assertFalse(signal.isDone());

            TaskBatchResult<Integer> result = draft.runAll();
            assertTrue(copied.get());
            assertTrue(signal.subscriptions.get() > 0);
            assertFalse(signal.premature.get());
            assertEquals(0, handoffs.get());
            assertEquals(0, bodies.get());
            assertFalse(signal.isCancelled());
            assertEquals(
                    CancellationReason.Kind.CANCELLED_BY_CALLER,
                    result.termination().cancellationReason().kind());
            assertEquals(
                    CancellationReason.Kind.CANCELLED_BY_PARENT_SCOPE,
                    result.results().get(0).cancellationReason().kind());
        } finally {
            signal.source.set(null);
            pool.shutdownNow();
            assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS));
        }
    }
}

// CONTRACT-TDD-020 | C-09 | One cancellation broadcast continues after refusals and preserves directly suppressed
// Errors.
package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.common.util.concurrent.ForwardingListenableFuture;
import com.google.common.util.concurrent.SettableFuture;
import com.google.common.util.concurrent.Uninterruptibles;
import io.github.monadrome.parallelinscope.CancellationReason;
import io.github.monadrome.parallelinscope.ImmediateResult;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.TaskBatchResult;
import java.time.Duration;
import java.util.Arrays;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0243")
class C0243CancellationBroadcastContractTest {
    private static final class RefusingThread extends Thread {
        private final int position;
        private final Error[] errors;
        private final AtomicBoolean armed;
        private final AtomicIntegerArray attempts;

        RefusingThread(
                Runnable command, int position, Error[] errors, AtomicBoolean armed, AtomicIntegerArray attempts) {
            super(command, "broadcast-worker-" + position);
            this.position = position;
            this.errors = errors;
            this.armed = armed;
            this.attempts = attempts;
        }

        @Override
        public void interrupt() {
            if (armed.get() && position < attempts.length()) {
                attempts.incrementAndGet(position);
                if (position < errors.length) {
                    throw errors[position];
                }
                if (position == errors.length) {
                    throw new SecurityException("runtime refusal");
                }
            }
            super.interrupt();
        }
    }

    @Test
    void allWorkersAreAttemptedAndDistinctEscapingErrorsStayDirectlyAttached() throws Exception {
        Error[] errors = {new AssertionError("one"), new AssertionError("two"), new AssertionError("three")};
        Throwable existing = new IllegalStateException("existing suppression");
        errors[1].addSuppressed(existing);
        AtomicBoolean armed = new AtomicBoolean();
        AtomicIntegerArray attempts = new AtomicIntegerArray(5);
        AtomicInteger threadIds = new AtomicInteger();
        AtomicInteger bodies = new AtomicInteger();
        CountDownLatch running = new CountDownLatch(5);
        CountDownLatch handedOff = new CountDownLatch(6);
        CountDownLatch release = new CountDownLatch(1);
        AtomicReference<Throwable> workerFailure = new AtomicReference<>();
        AtomicReference<Throwable> delivered = new AtomicReference<>();
        AtomicReference<Thread> deliveryThread = new AtomicReference<>();
        SettableFuture<Void> source = SettableFuture.create();

        ForwardingListenableFuture<Void> signal =
                new ForwardingListenableFuture.SimpleForwardingListenableFuture<Void>(source) {
                    @Override
                    public void addListener(Runnable listener, Executor executor) {
                        super.addListener(
                                () -> {
                                    try {
                                        listener.run();
                                    } catch (Throwable failure) {
                                        deliveryThread.set(Thread.currentThread());
                                        delivered.compareAndSet(null, failure);
                                    }
                                },
                                executor);
                    }
                };

        ThreadPoolExecutor pool =
                new ThreadPoolExecutor(
                        5,
                        5,
                        0,
                        TimeUnit.MILLISECONDS,
                        new LinkedBlockingQueue<Runnable>(),
                        command -> new RefusingThread(command, threadIds.getAndIncrement(), errors, armed, attempts)) {
                    @Override
                    public void execute(Runnable command) {
                        super.execute(command);
                        handedOff.countDown();
                    }
                };
        ExecutorService caller = Executors.newSingleThreadExecutor();
        ParId id = ParId.of("workers");

        try (ParRuntime runtime = ParRuntime.builder().register(id, pool).build()) {
            Future<TaskBatchResult<Integer>> run = caller.submit(() -> runtime.par(id)
                    .batch("broadcast", Duration.ofSeconds(20))
                    .cancelOn(signal)
                    .closeGrace(Duration.ZERO)
                    .map(Arrays.asList(0, 1, 2, 3, 4, 5), index -> {
                        bodies.incrementAndGet();
                        running.countDown();
                        try {
                            if (!Uninterruptibles.awaitUninterruptibly(release, 15, TimeUnit.SECONDS)) {
                                throw new AssertionError("Worker release gate expired");
                            }
                        } catch (Throwable failure) {
                            workerFailure.compareAndSet(null, failure);
                        }
                        return index;
                    })
                    .runAll());

            assertTrue(handedOff.await(5, TimeUnit.SECONDS));
            assertTrue(running.await(5, TimeUnit.SECONDS));
            assertEquals(5, bodies.get());
            armed.set(true);
            try {
                assertTrue(source.set(null));
                TaskBatchResult<Integer> result = run.get(5, TimeUnit.SECONDS);
                for (int index = 0; index < attempts.length(); index++) {
                    assertTrue(attempts.get(index) > 0, "Missing interruption for worker " + index);
                }
                assertEquals(6, result.results().size());
                for (ImmediateResult<Integer> task : result.results()) {
                    assertEquals(
                            CancellationReason.Kind.CANCELLED_BY_PARENT_SCOPE,
                            task.cancellationReason().kind());
                }
                assertEquals(5, bodies.get());
                assertNull(workerFailure.get());

                Throwable primary = delivered.get();
                assertNotNull(primary);
                assertNotNull(deliveryThread.get());
                Map<Throwable, Boolean> expected = new IdentityHashMap<>();
                for (Error error : errors) {
                    expected.put(error, Boolean.TRUE);
                }
                assertTrue(expected.remove(primary) != null);
                for (Throwable suppressed : primary.getSuppressed()) {
                    expected.remove(suppressed);
                }
                assertTrue(expected.isEmpty());
                boolean preserved = false;
                for (Throwable suppressed : errors[1].getSuppressed()) {
                    if (suppressed == existing) {
                        preserved = true;
                    }
                }
                assertTrue(preserved);
                if (primary != errors[1]) {
                    assertEquals(1, errors[1].getSuppressed().length);
                    assertSame(existing, errors[1].getSuppressed()[0]);
                }
            } finally {
                armed.set(false);
                release.countDown();
            }

            runtime.close();
            assertTrue(runtime.awaitQuiescence(Duration.ofSeconds(6)));
            assertEquals(5, bodies.get());
            assertNull(workerFailure.get());
        } finally {
            armed.set(false);
            release.countDown();
            source.set(null);
            pool.shutdownNow();
            caller.shutdownNow();
            assertTrue(pool.awaitTermination(6, TimeUnit.SECONDS));
            assertTrue(caller.awaitTermination(22, TimeUnit.SECONDS));
            assertNull(workerFailure.get());
        }
    }
}

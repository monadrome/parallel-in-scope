// CONTRACT-TDD-020 | C-09 | A broadcast continues after refusals without modifying application exceptions.
package io.github.monadrome.parallelinscope.consumer;

import static org.assertj.core.api.Assertions.assertThat;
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
import java.util.List;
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
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0243")
class C0243CancellationBroadcastContractTest {
    private static final class RefusingThread extends Thread {
        private final int position;
        private final Error[] errors;
        private final SecurityException runtimeRefusal;
        private final AtomicReference<Error> first;
        private final AtomicBoolean armed;
        private final AtomicIntegerArray attempts;

        RefusingThread(
                Runnable command,
                int position,
                Error[] errors,
                SecurityException runtimeRefusal,
                AtomicReference<Error> first,
                AtomicBoolean armed,
                AtomicIntegerArray attempts) {
            super(command, "broadcast-worker-" + position);
            this.position = position;
            this.errors = errors;
            this.runtimeRefusal = runtimeRefusal;
            this.first = first;
            this.armed = armed;
            this.attempts = attempts;
        }

        @Override
        public void interrupt() {
            if (armed.get() && position < attempts.length()) {
                attempts.incrementAndGet(position);
                if (position < errors.length) {
                    first.compareAndSet(null, errors[position]);
                    throw errors[position];
                }
                if (position == errors.length) {
                    throw runtimeRefusal;
                }
            }
            super.interrupt();
        }
    }

    @Test
    @DisplayName("Every worker is attempted and the first escaping error retains only application history")
    void allWorkersAreAttemptedAndDistinctEscapingErrorsStayDirectlyAttached() throws Exception {
        // Distinct types make a duplicated diagnostic distinguishable from a missing one.
        AtomicBoolean rendered = new AtomicBoolean();
        class Refusal extends AssertionError {
            Refusal(String message) {
                super(message);
            }

            @Override
            public String getMessage() {
                rendered.set(true);
                return super.getMessage();
            }

            @Override
            public String toString() {
                rendered.set(true);
                return super.toString();
            }

            @Override
            public StackTraceElement[] getStackTrace() {
                rendered.set(true);
                return super.getStackTrace();
            }
        }
        Error[] errors = {
            new Refusal("[private-0243] worker one") {},
            new Refusal("[private-0243] worker two") {},
            new Refusal("[private-0243] worker three") {}
        };
        SecurityException runtimeRefusal = new SecurityException("[private-0243] runtime refusal") {
            @Override
            public String getMessage() {
                rendered.set(true);
                return super.getMessage();
            }

            @Override
            public String toString() {
                rendered.set(true);
                return super.toString();
            }

            @Override
            public StackTraceElement[] getStackTrace() {
                rendered.set(true);
                return super.getStackTrace();
            }
        };
        AtomicReference<Error> first = new AtomicReference<>();
        Throwable existing = new IllegalStateException("[private-0243] existing suppression");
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
                        command -> new RefusingThread(
                                command, threadIds.getAndIncrement(), errors, runtimeRefusal, first, armed, attempts)) {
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
            try (BroadcastWarnings warnings = new BroadcastWarnings()) {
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
                assertSame(Thread.currentThread(), deliveryThread.get());
                assertEquals(
                        CancellationReason.Kind.CANCELLED_BY_CALLER,
                        result.termination().cancellationReason().kind());
                assertSame(first.get(), primary);
                assertEquals(0, errors[0].getSuppressed().length);
                assertEquals(1, errors[1].getSuppressed().length);
                assertSame(existing, errors[1].getSuppressed()[0]);
                assertEquals(0, errors[2].getSuppressed().length);

                assertThat(rendered.get()).isFalse();
                assertEquals(0, runtimeRefusal.getSuppressed().length);
                List<String> diagnostics =
                        warnings.failureTypes(List.of(errors[0], errors[1], errors[2], runtimeRefusal));
                assertEquals(3, diagnostics.size());
                assertThat(diagnostics)
                        .containsOnlyOnce(runtimeRefusal.getClass().getName());
                for (Error error : errors) {
                    assertThat(diagnostics)
                            .filteredOn(error.getClass().getName()::equals)
                            .hasSize(error == primary ? 0 : 1);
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

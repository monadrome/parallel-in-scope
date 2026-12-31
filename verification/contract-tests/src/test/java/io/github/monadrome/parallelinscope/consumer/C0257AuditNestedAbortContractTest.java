// CONTRACT-TDD-305 | C-05 Abort, interruption and ownership
package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.common.util.concurrent.MoreExecutors;
import com.google.common.util.concurrent.SettableFuture;
import io.github.monadrome.parallelinscope.Checkpoints;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.TaskGroupResult;
import io.github.monadrome.parallelinscope.TaskKey;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0257")
class C0257AuditNestedAbortContractTest {
    @Test
    void enclosingRequestAttemptsBothArmedAbortsBeforeSharedInterrupt() throws Exception {
        AtomicInteger outerCalls = new AtomicInteger();
        AtomicInteger innerCalls = new AtomicInteger();
        AtomicReference<Thread> outerThread = new AtomicReference<>();
        AtomicReference<Thread> innerThread = new AtomicReference<>();
        AtomicReference<Boolean> firstInterrupt = new AtomicReference<>();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        AtomicBoolean interruptedWait = new AtomicBoolean();
        CountDownLatch ready = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        SettableFuture<Void> request = SettableFuture.create();
        ExecutorService worker = Executors.newSingleThreadExecutor(command -> new Thread(command) {
            @Override
            public void interrupt() {
                if (this == innerThread.get()) {
                    firstInterrupt.compareAndSet(null, outerCalls.get() == 1 && innerCalls.get() == 1);
                }
                super.interrupt();
            }
        });
        ExecutorService direct = MoreExecutors.newDirectExecutorService();
        ExecutorService caller = Executors.newSingleThreadExecutor();
        ParId work = ParId.of("worker");
        ParId inline = ParId.of("inline");

        try (ParRuntime runtime = ParRuntime.builder()
                .register(work, worker)
                .register(inline, direct)
                .build()) {
            Future<TaskGroupResult<Void>> run = caller.submit(() -> runtime.group("outer", Duration.ofSeconds(20))
                    .cancelOn(request)
                    .closeGrace(Duration.ofSeconds(5))
                    .par(TaskKey.<Void>named("parent"), runtime.par(work), () -> {
                        outerThread.set(Thread.currentThread());
                        try (Checkpoints.Registration outer = Checkpoints.onCancellation(() -> {
                            outerCalls.incrementAndGet();
                            throw new IllegalStateException("abort failure");
                        })) {
                            TaskGroupResult<Void> unused = runtime.groupInheriting("inner")
                                    .par(TaskKey.<Void>named("child"), runtime.par(inline), () -> {
                                        try (Checkpoints.Registration inner =
                                                Checkpoints.onCancellation(innerCalls::incrementAndGet)) {
                                            innerThread.set(Thread.currentThread());
                                            ready.countDown();
                                            try {
                                                release.await(12, TimeUnit.SECONDS);
                                            } catch (InterruptedException expected) {
                                                interruptedWait.set(true);
                                            }
                                        } catch (Throwable problem) {
                                            failure.compareAndSet(null, problem);
                                        }
                                        return null;
                                    })
                                    .runAll();
                        } catch (Throwable problem) {
                            failure.compareAndSet(null, problem);
                        }
                        return null;
                    })
                    .runAll());

            assertTrue(ready.await(5, TimeUnit.SECONDS));
            assertSame(outerThread.get(), innerThread.get());
            assertTrue(request.set(null));
            TaskGroupResult<Void> result = run.get(8, TimeUnit.SECONDS);
            assertTrue(result.executionExitConfirmed());
            assertNull(failure.get());
            assertTrue(interruptedWait.get());
            assertEquals(Boolean.TRUE, firstInterrupt.get());
            assertEquals(1, outerCalls.get());
            assertEquals(1, innerCalls.get());
        } finally {
            release.countDown();
            request.set(null);
            caller.shutdownNow();
            direct.shutdownNow();
            worker.shutdownNow();
            assertTrue(caller.awaitTermination(5, TimeUnit.SECONDS));
            assertTrue(worker.awaitTermination(5, TimeUnit.SECONDS));
        }
    }
}

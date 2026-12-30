package io.github.monadrome.parallelinscope.consumer;

import static io.github.monadrome.parallelinscope.CancellationReason.Kind.CANCELLED_BY_CALLER;
import static io.github.monadrome.parallelinscope.CancellationReason.Kind.CANCELLED_BY_PARENT_SCOPE;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.common.util.concurrent.SettableFuture;
import io.github.monadrome.parallelinscope.Checkpoints;
import io.github.monadrome.parallelinscope.TaskGroupResult;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0205")
class C0205AbortBeforeInterruptContractTest extends DeadlineScopeFixture {
    @Test
    void liveAbortsRunBeforeInterruptionAndLateRegistrationIsImmediate() throws Exception {
        SettableFuture<Integer> request = SettableFuture.create();
        AtomicInteger live = new AtomicInteger();
        AtomicInteger disarmed = new AtomicInteger();
        AtomicInteger throwing = new AtomicInteger();
        AtomicInteger atInterrupt = new AtomicInteger();
        AtomicInteger immediate = new AtomicInteger();
        AtomicReference<Thread> registeredBy = new AtomicReference<>();
        AtomicReference<Thread> ranOn = new AtomicReference<>();
        CountDownLatch ready = new CountDownLatch(1);
        Future<TaskGroupResult<Void>> running = workers.submit(() -> runtime.group("abort", LONG)
                .cancelOn(request)
                .closeGrace(GUARD)
                .par(FIRST, runtime.par(WORKER), () -> {
                    Checkpoints.Registration closed = Checkpoints.onCancellation(disarmed::incrementAndGet);
                    closed.close();
                    closed.close();
                    try (Checkpoints.Registration first = Checkpoints.onCancellation(live::incrementAndGet);
                            Checkpoints.Registration second = Checkpoints.onCancellation(() -> {
                                throwing.incrementAndGet();
                                throw new IllegalStateException("hook");
                            })) {
                        ready.countDown();
                        try {
                            new CountDownLatch(1).await(12, SECONDS);
                        } catch (InterruptedException expected) {
                            atInterrupt.set(live.get() + throwing.get());
                            registeredBy.set(Thread.currentThread());
                            try (Checkpoints.Registration late = Checkpoints.onCancellation(() -> {
                                ranOn.set(Thread.currentThread());
                                immediate.incrementAndGet();
                            })) {
                                assertEquals(1, immediate.get());
                            } finally {
                                // Restore the flag consumed by the latch after observing the late callback.
                                Thread.currentThread().interrupt();
                            }
                        }
                        return 12;
                    }
                })
                .runAll());
        assertTrue(ready.await(6, SECONDS));
        assertTrue(request.setException(new IllegalArgumentException("stop")));
        TaskGroupResult<Void> result = bounded(running);
        cancelled(result.termination(), CANCELLED_BY_CALLER);
        cancelled(result.resultOf(FIRST), CANCELLED_BY_PARENT_SCOPE);
        assertEquals(2, atInterrupt.get());
        assertEquals(1, throwing.get());
        assertEquals(1, live.get());
        assertEquals(0, disarmed.get());
        assertEquals(1, immediate.get());
        assertSame(registeredBy.get(), ranOn.get());
        assertFalse(request.isCancelled());
    }
}

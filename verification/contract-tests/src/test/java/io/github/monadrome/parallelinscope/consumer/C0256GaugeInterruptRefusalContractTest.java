// CONTRACT-TDD-209 | C-09 Delivery failures
package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.common.util.concurrent.SettableFuture;
import io.github.monadrome.parallelinscope.CancellationReason;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.TaskGroupResult;
import io.github.monadrome.parallelinscope.TaskKey;
import java.time.Duration;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0256")
class C0256GaugeInterruptRefusalContractTest {
    @Test
    void refusingWorkersCannotPreventOtherAttemptsOrSettlement() throws Exception {
        Set<Thread> active = ConcurrentHashMap.newKeySet();
        Set<Thread> attempted = ConcurrentHashMap.newKeySet();
        AtomicBoolean refuse = new AtomicBoolean();
        CountDownLatch entered = new CountDownLatch(2);
        CountDownLatch interrupts = new CountDownLatch(2);
        CountDownLatch release = new CountDownLatch(1);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        SettableFuture<Void> signal = SettableFuture.create();
        ExecutorService caller = Executors.newSingleThreadExecutor();
        ExecutorService workers = Executors.newFixedThreadPool(2, command -> new Thread(command) {
            @Override
            public void interrupt() {
                if (refuse.get() && active.contains(this)) {
                    if (attempted.add(this)) {
                        interrupts.countDown();
                    }
                    throw new SecurityException("Interrupt refused");
                }
                super.interrupt();
            }
        });
        Callable<Integer> hold = () -> {
            active.add(Thread.currentThread());
            entered.countDown();
            try {
                if (!release.await(20, TimeUnit.SECONDS)) {
                    throw new AssertionError("Worker gate expired");
                }
                return 1;
            } catch (Exception | Error problem) {
                failure.compareAndSet(null, problem);
                throw problem;
            }
        };
        ParId id = ParId.of("workers");

        try (ParRuntime runtime = ParRuntime.builder().register(id, workers).build()) {
            Future<TaskGroupResult<Void>> call = caller.submit(() -> runtime.group("group", Duration.ofSeconds(30))
                    .closeGrace(Duration.ZERO)
                    .cancelOn(signal)
                    .par(TaskKey.<Integer>named("a"), runtime.par(id), hold)
                    .par(TaskKey.<Integer>named("b"), runtime.par(id), hold)
                    .runAll());
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                assertEquals(2, active.size());
                refuse.set(true);
                assertTrue(signal.set(null));
                assertTrue(interrupts.await(5, TimeUnit.SECONDS));
                TaskGroupResult<Void> result = call.get(5, TimeUnit.SECONDS);
                assertEquals(active, attempted);
                assertEquals(
                        CancellationReason.Kind.CANCELLED_BY_CALLER,
                        result.termination().cancellationReason().kind());
                CancellationReason.Kind parent = CancellationReason.Kind.CANCELLED_BY_PARENT_SCOPE;
                assertEquals(parent, result.resultOf("a").cancellationReason().kind());
                assertEquals(parent, result.resultOf("b").cancellationReason().kind());
                assertEquals(2, result.unexitedExecutions().size());
            } finally {
                refuse.set(false);
                release.countDown();
            }
            runtime.close();
            assertTrue(runtime.awaitQuiescence(Duration.ofSeconds(5)));
            assertNull(failure.get());
        } finally {
            refuse.set(false);
            release.countDown();
            signal.set(null);
            caller.shutdownNow();
            workers.shutdownNow();
            assertTrue(caller.awaitTermination(6, TimeUnit.SECONDS));
            assertTrue(workers.awaitTermination(6, TimeUnit.SECONDS));
        }
    }
}

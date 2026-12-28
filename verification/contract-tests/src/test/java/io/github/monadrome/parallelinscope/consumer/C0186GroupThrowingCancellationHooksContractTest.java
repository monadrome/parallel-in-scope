package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.common.util.concurrent.SettableFuture;
import com.google.common.util.concurrent.Uninterruptibles;
import io.github.monadrome.parallelinscope.Checkpoints;
import io.github.monadrome.parallelinscope.Par;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.ParRuntimeStats;
import io.github.monadrome.parallelinscope.ScopeLifecycleMetrics;
import io.github.monadrome.parallelinscope.ScopeTermination;
import io.github.monadrome.parallelinscope.TaskGroupResult;
import io.github.monadrome.parallelinscope.TaskKey;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0186")
class C0186GroupThrowingCancellationHooksContractTest {
    @Test
    void throwingActiveAndLateAbortsStillDeliverNormalCancellation() throws Exception {
        ExecutorService worker = Executors.newSingleThreadExecutor();
        ExecutorService caller = Executors.newSingleThreadExecutor();
        SettableFuture<String> request = SettableFuture.create();
        CountDownLatch ready = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch exited = new CountDownLatch(1);
        AtomicInteger activeCalls = new AtomicInteger();
        AtomicInteger lateCalls = new AtomicInteger();
        AtomicInteger callsAtReturn = new AtomicInteger(-1);
        AtomicReference<Thread> activeThread = new AtomicReference<>();
        AtomicReference<Thread> lateThread = new AtomicReference<>();
        AtomicReference<Thread> memberThread = new AtomicReference<>();
        ParId id = ParId.of("worker");
        try (ParRuntime runtime = ParRuntime.builder()
                .register(id, worker)
                .recordScopeLifecycleMetrics()
                .build()) {
            Par par = runtime.par(id);
            Future<TaskGroupResult<Void>> run = caller.submit(() -> runtime.group("hooks", Duration.ofSeconds(60))
                    .cancelOn(request)
                    .par(TaskKey.<String>named("guarded"), par, () -> {
                        memberThread.set(Thread.currentThread());
                        try (Checkpoints.Registration active = Checkpoints.onCancellation(() -> {
                            activeThread.set(Thread.currentThread());
                            activeCalls.incrementAndGet();
                            throw new IllegalStateException("active abort");
                        })) {
                            ready.countDown();
                            if (!Uninterruptibles.awaitUninterruptibly(release, 30, TimeUnit.SECONDS)) {
                                throw new IllegalStateException("release timed out");
                            }
                            try (Checkpoints.Registration late = Checkpoints.onCancellation(() -> {
                                lateThread.set(Thread.currentThread());
                                lateCalls.incrementAndGet();
                                throw new IllegalStateException("late abort");
                            })) {
                                callsAtReturn.set(lateCalls.get());
                                late.close();
                            }
                            active.close();
                            return "finished";
                        } finally {
                            exited.countDown();
                        }
                    })
                    .runAll());
            try {
                assertTrue(ready.await(10, TimeUnit.SECONDS));
                assertTrue(request.set("stop"));
                assertEquals(1, activeCalls.get());
                assertSame(Thread.currentThread(), activeThread.get());
            } finally {
                release.countDown();
            }
            TaskGroupResult<Void> result = run.get(15, TimeUnit.SECONDS);
            assertTrue(exited.await(10, TimeUnit.SECONDS));
            assertEquals(1, activeCalls.get());
            assertEquals(1, callsAtReturn.get());
            assertEquals(1, lateCalls.get());
            assertSame(memberThread.get(), lateThread.get());
            assertEquals("stop", request.get(1, TimeUnit.SECONDS));
            assertEquals(ScopeTermination.Kind.CANCELLED, result.termination().kind());
            ScopeLifecycleMetrics.Counts counts =
                    runtime.scopeLifecycleMetrics().scope(ParRuntimeStats.Kind.GROUP);
            assertEquals(1L, counts.started());
            assertEquals(1L, counts.delivered());
            assertEquals(0L, counts.cleanupAttempts());
            assertEquals(0L, counts.cleanupFailures());
            for (ScopeLifecycleMetrics.Stage stage : ScopeLifecycleMetrics.Stage.values()) {
                assertEquals(0L, counts.undelivered(stage), stage.name());
                assertEquals(0L, counts.undeliveredDuration(stage).count(), stage.name());
            }
        } finally {
            release.countDown();
            request.set("stop");
            caller.shutdownNow();
            worker.shutdownNow();
            assertTrue(caller.awaitTermination(10, TimeUnit.SECONDS));
            assertTrue(worker.awaitTermination(10, TimeUnit.SECONDS));
        }
    }
}

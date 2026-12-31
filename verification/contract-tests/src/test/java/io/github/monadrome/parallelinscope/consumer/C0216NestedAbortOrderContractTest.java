package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.common.util.concurrent.MoreExecutors;
import com.google.common.util.concurrent.SettableFuture;
import com.google.common.util.concurrent.Uninterruptibles;
import io.github.monadrome.parallelinscope.CancellationReason;
import io.github.monadrome.parallelinscope.Checkpoints;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.TaskBatchResult;
import java.time.Duration;
import java.util.Collections;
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

@Tag("C-0216")
class C0216NestedAbortOrderContractTest {
    @Test
    void attemptsEveryArmedAbortBeforeInterrupt() throws Exception {
        AtomicInteger outerAbort = new AtomicInteger();
        AtomicInteger innerAbort = new AtomicInteger();
        AtomicInteger throwingAbort = new AtomicInteger();
        AtomicInteger disarmed = new AtomicInteger();
        AtomicBoolean watching = new AtomicBoolean();
        AtomicBoolean premature = new AtomicBoolean();
        AtomicReference<Throwable> problem = new AtomicReference<>();
        CountDownLatch armed = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch interrupted = new CountDownLatch(1);
        ExecutorService worker = Executors.newSingleThreadExecutor(command -> new Thread(command) {
            @Override
            public void interrupt() {
                if (watching.get()) {
                    if (outerAbort.get() != 1 || innerAbort.get() != 1 || throwingAbort.get() != 1) {
                        premature.set(true);
                    }
                    interrupted.countDown();
                }
                super.interrupt();
            }
        });
        ExecutorService inline = MoreExecutors.newDirectExecutorService();
        ExecutorService caller = Executors.newSingleThreadExecutor();
        ParId background = ParId.of("worker");
        ParId direct = ParId.of("inline");
        SettableFuture<Void> signal = SettableFuture.create();
        try (ParRuntime runtime = ParRuntime.builder()
                .register(background, worker)
                .register(direct, inline)
                .build()) {
            Future<TaskBatchResult<Integer>> call = caller.submit(() -> runtime.par(background)
                    .batch("outer", Duration.ofSeconds(20))
                    .closeGrace(Duration.ZERO)
                    .cancelOn(signal)
                    .map(Collections.singletonList(1), x -> {
                        try (Checkpoints.Registration a = Checkpoints.onCancellation(outerAbort::incrementAndGet)) {
                            TaskBatchResult<Integer> unused = runtime.par(direct)
                                    .batchInheriting("inner")
                                    .map(Collections.singletonList(x), y -> {
                                        try {
                                            Checkpoints.Registration off =
                                                    Checkpoints.onCancellation(disarmed::incrementAndGet);
                                            off.close();
                                            off.close();
                                            try (Checkpoints.Registration b =
                                                            Checkpoints.onCancellation(innerAbort::incrementAndGet);
                                                    Checkpoints.Registration c = Checkpoints.onCancellation(() -> {
                                                        throwingAbort.incrementAndGet();
                                                        throw new Exception("abort");
                                                    })) {
                                                watching.set(true);
                                                armed.countDown();
                                                if (!Uninterruptibles.awaitUninterruptibly(
                                                        release, 12, TimeUnit.SECONDS)) {
                                                    throw new AssertionError("Release timed out");
                                                }
                                            }
                                        } catch (Throwable t) {
                                            problem.compareAndSet(null, t);
                                        } finally {
                                            watching.set(false);
                                        }
                                        return y;
                                    })
                                    .runAll();
                        } catch (Throwable t) {
                            problem.compareAndSet(null, t);
                        }
                        return x;
                    })
                    .runAll());
            try {
                assertTrue(armed.await(5, TimeUnit.SECONDS));
                assertTrue(signal.set(null));
                assertTrue(interrupted.await(5, TimeUnit.SECONDS));
                assertFalse(premature.get());
                assertEquals(1, outerAbort.get());
                assertEquals(1, innerAbort.get());
                assertEquals(1, throwingAbort.get());
                assertEquals(0, disarmed.get());
                assertEquals(
                        CancellationReason.Kind.CANCELLED_BY_CALLER,
                        call.get(5, TimeUnit.SECONDS)
                                .termination()
                                .cancellationReason()
                                .kind());
            } finally {
                release.countDown();
            }
            runtime.close();
            assertTrue(runtime.awaitQuiescence(Duration.ofSeconds(5)));
            if (problem.get() != null) throw new AssertionError(problem.get());
            assertEquals(1, innerAbort.get());
            assertEquals(1, outerAbort.get());
        } finally {
            release.countDown();
            caller.shutdownNow();
            worker.shutdownNow();
            inline.shutdownNow();
            boolean callerDone = caller.awaitTermination(5, TimeUnit.SECONDS);
            boolean workerDone = worker.awaitTermination(5, TimeUnit.SECONDS);
            assertTrue(callerDone && workerDone);
        }
    }
}

// CONTRACT-TDD-205 | C-05 Abort, interruption and ownership
package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.common.util.concurrent.MoreExecutors;
import com.google.common.util.concurrent.SettableFuture;
import com.google.common.util.concurrent.Uninterruptibles;
import io.github.monadrome.parallelinscope.CancellationReason;
import io.github.monadrome.parallelinscope.Checkpoints;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.TaskGroupResult;
import io.github.monadrome.parallelinscope.TaskKey;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0254")
class C0254GaugeAbortOwnershipContractTest {
    @Test
    void cancellationAfterInlineChildExitOnlyAbortsLiveParentResources() throws Exception {
        ExecutorService worker = Executors.newSingleThreadExecutor();
        ExecutorService direct = MoreExecutors.newDirectExecutorService();
        ParId outer = ParId.of("worker");
        ParId inner = ParId.of("inline");
        SettableFuture<Void> signal = SettableFuture.create();
        AtomicInteger childCalls = new AtomicInteger();
        AtomicInteger closedCalls = new AtomicInteger();
        AtomicInteger liveCalls = new AtomicInteger();
        AtomicInteger failedCalls = new AtomicInteger();
        CountDownLatch attempts = new CountDownLatch(2);
        CompletableFuture<Boolean> witnessed = new CompletableFuture<>();

        try (ParRuntime runtime = ParRuntime.builder()
                .register(outer, worker)
                .register(inner, direct)
                .build()) {
            TaskGroupResult<Void> result = runtime.group("parent", Duration.ofSeconds(15))
                    .cancelOn(signal)
                    .closeGrace(Duration.ofSeconds(6))
                    .par(TaskKey.<Integer>named("owner"), runtime.par(outer), () -> {
                        try (Checkpoints.Registration live = Checkpoints.onCancellation(() -> {
                                    liveCalls.incrementAndGet();
                                    attempts.countDown();
                                });
                                Checkpoints.Registration broken = Checkpoints.onCancellation(() -> {
                                    failedCalls.incrementAndGet();
                                    attempts.countDown();
                                    throw new IllegalStateException("abort failure");
                                })) {
                            Checkpoints.onCancellation(closedCalls::incrementAndGet)
                                    .close();
                            Thread owner = Thread.currentThread();
                            runtime.groupInheriting("nested")
                                    .par(TaskKey.<Integer>named("child"), runtime.par(inner), () -> {
                                        if (Thread.currentThread() != owner) {
                                            throw new AssertionError("Expected inline execution");
                                        }
                                        Checkpoints.onCancellation(childCalls::incrementAndGet);
                                        return 1;
                                    })
                                    .runAll()
                                    .orThrow();
                            if (!signal.set(null)) {
                                throw new AssertionError("Signal already completed");
                            }
                            witnessed.complete(Uninterruptibles.awaitUninterruptibly(attempts, 4, TimeUnit.SECONDS));
                            return 2;
                        } catch (Exception | Error failure) {
                            witnessed.completeExceptionally(failure);
                            throw failure;
                        }
                    })
                    .runAll();

            assertTrue(witnessed.get(6, TimeUnit.SECONDS));
            assertTrue(result.executionExitConfirmed());
            assertEquals(
                    CancellationReason.Kind.CANCELLED_BY_PARENT_SCOPE,
                    result.resultOf("owner").cancellationReason().kind());
            assertEquals(1, liveCalls.get());
            assertEquals(1, failedCalls.get());
            assertEquals(0, closedCalls.get());
            assertEquals(0, childCalls.get());
        } finally {
            signal.set(null);
            direct.shutdownNow();
            worker.shutdownNow();
            assertTrue(worker.awaitTermination(6, TimeUnit.SECONDS));
        }
    }
}

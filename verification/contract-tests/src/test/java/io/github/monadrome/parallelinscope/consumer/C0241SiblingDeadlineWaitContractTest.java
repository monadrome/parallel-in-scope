// CONTRACT-TDD-021 | C-07 | A sibling deadline overrides an unsuccessful wait with local time left.
package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.common.util.concurrent.Uninterruptibles;
import io.github.monadrome.parallelinscope.CancellationReason;
import io.github.monadrome.parallelinscope.Checkpoints;
import io.github.monadrome.parallelinscope.JoinPolicy;
import io.github.monadrome.parallelinscope.LeanCancellationException;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.TaskGroupResult;
import io.github.monadrome.parallelinscope.TaskKey;
import io.github.monadrome.parallelinscope.TaskOptions;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0241")
class C0241SiblingDeadlineWaitContractTest {
    @Test
    void propagatedExpiryMustBeAcknowledgedDespitePositiveLocalBudget() throws Exception {
        ExecutorService workers = Executors.newFixedThreadPool(2);
        CountDownLatch waiting = new CountDownLatch(1);
        CountDownLatch abortStarted = new CountDownLatch(1);
        AtomicBoolean positive = new AtomicBoolean();
        CompletableFuture<Boolean> acknowledged = new CompletableFuture<>();
        CountDownLatch unsuccessful = new CountDownLatch(1) {
            @Override
            public boolean await(long timeout, TimeUnit unit) {
                waiting.countDown();
                if (!Uninterruptibles.awaitUninterruptibly(abortStarted, 6, TimeUnit.SECONDS)) {
                    throw new AssertionError("No propagated cancellation reached the waiter");
                }
                Thread.interrupted();
                positive.set(Checkpoints.remaining().get().compareTo(Duration.ZERO) > 0);
                return false;
            }
        };
        ParId id = ParId.of("workers");
        TaskKey<Void> waiter = TaskKey.named("waiter");
        TaskKey<Void> shorter = TaskKey.named("shorter");

        try (ParRuntime runtime = ParRuntime.builder().register(id, workers).build()) {
            TaskGroupResult<Void> result = runtime.group("siblings", Duration.ofSeconds(20))
                    .joinPolicy(JoinPolicy.AWAIT_ALL)
                    .closeGrace(Duration.ofSeconds(5))
                    .par(waiter, runtime.par(id), () -> {
                        try (Checkpoints.Registration registration =
                                Checkpoints.onCancellation(abortStarted::countDown)) {
                            try {
                                Checkpoints.checkAwait(unsuccessful, Duration.ofMillis(50));
                                acknowledged.complete(false);
                            } catch (LeanCancellationException expected) {
                                acknowledged.complete(true);
                            }
                        } catch (Throwable failure) {
                            acknowledged.completeExceptionally(failure);
                        }
                        return null;
                    })
                    .par(shorter, runtime.par(id), TaskOptions.timeout(Duration.ofSeconds(1)), () -> {
                        if (!waiting.await(4, TimeUnit.SECONDS)) {
                            throw new AssertionError("Waiter never entered adapter");
                        }
                        Checkpoints.checkSleep(Duration.ofSeconds(8));
                        return null;
                    })
                    .runAll();

            assertTrue(acknowledged.get(5, TimeUnit.SECONDS));
            assertTrue(positive.get());
            assertEquals(
                    CancellationReason.Kind.DEADLINE_EXCEEDED,
                    result.termination().cancellationReason().kind());
            assertEquals(
                    CancellationReason.Kind.DEADLINE_EXCEEDED,
                    result.resultOf(waiter).cancellationReason().kind());
            assertEquals(
                    CancellationReason.Kind.DEADLINE_EXCEEDED,
                    result.resultOf(shorter).cancellationReason().kind());
        } finally {
            waiting.countDown();
            abortStarted.countDown();
            workers.shutdownNow();
            assertTrue(workers.awaitTermination(5, TimeUnit.SECONDS));
        }
    }
}

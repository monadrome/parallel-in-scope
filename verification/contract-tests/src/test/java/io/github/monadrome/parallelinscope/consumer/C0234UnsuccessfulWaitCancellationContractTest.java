// CONTRACT-TDD-012 | C-07 | A committed request overrides an unsuccessful caller-limited wait.
package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.common.util.concurrent.MoreExecutors;
import com.google.common.util.concurrent.SettableFuture;
import io.github.monadrome.parallelinscope.CancellationReason;
import io.github.monadrome.parallelinscope.Checkpoints;
import io.github.monadrome.parallelinscope.LeanCancellationException;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.TaskGroupResult;
import io.github.monadrome.parallelinscope.TaskKey;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0234")
class C0234UnsuccessfulWaitCancellationContractTest {
    @Test
    void requestCommittedBeforeFalseReturnsMustBeAcknowledged() throws Exception {
        ExecutorService executor = MoreExecutors.newDirectExecutorService();
        SettableFuture<Void> signal = SettableFuture.create();
        AtomicBoolean committed = new AtomicBoolean();
        CompletableFuture<Boolean> acknowledged = new CompletableFuture<>();
        CountDownLatch latch = new CountDownLatch(1) {
            @Override
            public boolean await(long timeout, TimeUnit unit) throws InterruptedException {
                boolean acquired = super.await(timeout, unit);
                assertFalse(acquired);
                assertTrue(signal.set(null));
                Thread.interrupted();
                assertThrows(LeanCancellationException.class, Checkpoints::checkpoint);
                committed.set(true);
                Thread.interrupted();
                return false;
            }
        };
        ParId id = ParId.of("inline");
        TaskKey<Void> member = TaskKey.named("waiter");

        try (ParRuntime runtime = ParRuntime.builder().register(id, executor).build()) {
            TaskGroupResult<Void> result = runtime.group("wait", Duration.ofSeconds(10))
                    .cancelOn(signal)
                    .par(member, runtime.par(id), () -> {
                        try {
                            Checkpoints.checkAwait(latch, Duration.ofMillis(40));
                            acknowledged.complete(false);
                        } catch (LeanCancellationException expected) {
                            acknowledged.complete(true);
                        } catch (Throwable failure) {
                            acknowledged.completeExceptionally(failure);
                        } finally {
                            Thread.interrupted();
                        }
                        return null;
                    })
                    .runAll();

            assertTrue(acknowledged.get(3, TimeUnit.SECONDS));
            assertTrue(committed.get());
            assertEquals(
                    CancellationReason.Kind.CANCELLED_BY_CALLER,
                    result.termination().cancellationReason().kind());
        } finally {
            latch.countDown();
            Thread.interrupted();
            executor.shutdownNow();
        }
    }
}

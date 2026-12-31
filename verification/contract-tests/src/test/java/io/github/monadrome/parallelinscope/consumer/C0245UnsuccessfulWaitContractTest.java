// CONTRACT-TDD-007 | C-07 Unsuccessful waits
package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.common.util.concurrent.MoreExecutors;
import com.google.common.util.concurrent.SettableFuture;
import com.google.common.util.concurrent.Uninterruptibles;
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

@Tag("C-0245")
class C0245UnsuccessfulWaitContractTest {
    @Test
    public void committedRequestOverridesElapsedCallerWaitLimit() throws Exception {
        ExecutorService direct = MoreExecutors.newDirectExecutorService();
        SettableFuture<Void> signal = SettableFuture.create();
        CountDownLatch abort = new CountDownLatch(1);
        AtomicBoolean timedOut = new AtomicBoolean();
        AtomicBoolean returningFalse = new AtomicBoolean();
        CompletableFuture<Boolean> acknowledged = new CompletableFuture<>();

        CountDownLatch controlled = new CountDownLatch(1) {
            @Override
            public boolean await(long timeout, TimeUnit unit) throws InterruptedException {
                if (super.await(timeout, unit)) {
                    throw new AssertionError("Unexpected latch release");
                }
                timedOut.set(true);
                if (!signal.set(null)) {
                    throw new AssertionError("Unexpected prior request");
                }
                if (!Uninterruptibles.awaitUninterruptibly(abort, 2, TimeUnit.SECONDS)) {
                    throw new AssertionError("Cancellation was not delivered");
                }
                Thread.interrupted();
                returningFalse.set(true);
                return false;
            }
        };

        ParId id = ParId.of("inline");
        TaskKey<Boolean> task = TaskKey.named("waiter");
        try (ParRuntime runtime = ParRuntime.builder().register(id, direct).build()) {
            TaskGroupResult<Void> result = runtime.group("wait", Duration.ofSeconds(10))
                    .cancelOn(signal)
                    .par(task, runtime.par(id), () -> {
                        try (Checkpoints.Registration registration = Checkpoints.onCancellation(abort::countDown)) {
                            try {
                                boolean value = Checkpoints.checkAwait(controlled, 20, TimeUnit.MILLISECONDS);
                                acknowledged.complete(false);
                                return value;
                            } catch (LeanCancellationException expected) {
                                acknowledged.complete(returningFalse.get());
                                throw expected;
                            }
                        } catch (LeanCancellationException expected) {
                            throw expected;
                        } catch (Throwable failure) {
                            acknowledged.completeExceptionally(failure);
                            return false;
                        } finally {
                            Thread.interrupted();
                        }
                    })
                    .runAll();

            Thread.interrupted();
            assertTrue(timedOut.get());
            assertTrue(returningFalse.get());
            assertTrue(acknowledged.get(2, TimeUnit.SECONDS));
            assertEquals(
                    CancellationReason.Kind.CANCELLED_BY_CALLER,
                    result.termination().cancellationReason().kind());
            assertEquals(
                    CancellationReason.Kind.CANCELLED_BY_PARENT_SCOPE,
                    result.resultOf(task).cancellationReason().kind());
        } finally {
            controlled.countDown();
            Thread.interrupted();
            direct.shutdownNow();
        }
    }
}

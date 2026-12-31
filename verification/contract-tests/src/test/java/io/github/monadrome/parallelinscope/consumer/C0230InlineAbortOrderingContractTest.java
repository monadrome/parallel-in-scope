// CONTRACT-TDD-008 | C-05 | Shared-thread aborts precede adapter interruption.
package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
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
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0230")
class C0230InlineAbortOrderingContractTest {
    @Test
    void bothArmedResourcesAreAttemptedBeforeFirstInterrupt() throws Exception {
        AtomicInteger outerAborts = new AtomicInteger();
        AtomicInteger innerAborts = new AtomicInteger();
        AtomicBoolean observing = new AtomicBoolean();
        CompletableFuture<Integer> atInterrupt = new CompletableFuture<>();
        CompletableFuture<Boolean> translated = new CompletableFuture<>();
        CompletableFuture<TaskGroupResult<Void>> nested = new CompletableFuture<>();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch blocker = new CountDownLatch(1) {
            @Override
            public boolean await(long timeout, TimeUnit unit) throws InterruptedException {
                observing.set(true);
                entered.countDown();
                return super.await(timeout, unit);
            }
        };
        ExecutorService caller = Executors.newSingleThreadExecutor(command -> new Thread(command) {
            @Override
            public void interrupt() {
                if (observing.get()) {
                    atInterrupt.complete(outerAborts.get() * 10 + innerAborts.get());
                }
                super.interrupt();
            }
        });
        ExecutorService inline = MoreExecutors.newDirectExecutorService();
        SettableFuture<Void> signal = SettableFuture.create();
        ParId id = ParId.of("inline");
        TaskKey<Void> outer = TaskKey.named("outer");
        TaskKey<Void> inner = TaskKey.named("inner");

        try (ParRuntime runtime = ParRuntime.builder().register(id, inline).build()) {
            Future<TaskGroupResult<Void>> invocation = caller.submit(() -> runtime.group("root", Duration.ofSeconds(20))
                    .cancelOn(signal)
                    .par(outer, runtime.par(id), () -> {
                        try (Checkpoints.Registration resource = Checkpoints.onCancellation(() -> {
                            outerAborts.incrementAndGet();
                            throw new Exception("abort failed");
                        })) {
                            TaskGroupResult<Void> child = runtime.groupInheriting("child")
                                    .par(inner, runtime.par(id), () -> {
                                        try (Checkpoints.Registration registration =
                                                Checkpoints.onCancellation(innerAborts::incrementAndGet)) {
                                            try {
                                                Checkpoints.checkAwait(blocker, Duration.ofSeconds(12));
                                                translated.complete(false);
                                            } catch (LeanCancellationException expected) {
                                                translated.complete(
                                                        Thread.currentThread().isInterrupted());
                                                throw expected;
                                            } finally {
                                                observing.set(false);
                                            }
                                        } catch (LeanCancellationException expected) {
                                            throw expected;
                                        } catch (Throwable failure) {
                                            translated.completeExceptionally(failure);
                                            throw failure;
                                        }
                                        return null;
                                    })
                                    .runAll();
                            nested.complete(child);
                        } catch (Throwable failure) {
                            nested.completeExceptionally(failure);
                            throw failure;
                        }
                        return null;
                    })
                    .runAll());

            assertTrue(entered.await(5, TimeUnit.SECONDS));
            assertTrue(signal.set(null));
            assertEquals(Integer.valueOf(11), atInterrupt.get(5, TimeUnit.SECONDS));
            assertTrue(translated.get(5, TimeUnit.SECONDS));
            TaskGroupResult<Void> result = invocation.get(5, TimeUnit.SECONDS);
            TaskGroupResult<Void> child = nested.get(5, TimeUnit.SECONDS);
            assertEquals(
                    CancellationReason.Kind.CANCELLED_BY_CALLER,
                    result.termination().cancellationReason().kind());
            assertEquals(
                    CancellationReason.Kind.CANCELLED_BY_PARENT_SCOPE,
                    child.resultOf(inner).cancellationReason().kind());
            assertEquals(1, outerAborts.get());
            assertEquals(1, innerAborts.get());
        } finally {
            observing.set(false);
            blocker.countDown();
            signal.set(null);
            inline.shutdownNow();
            caller.shutdownNow();
            assertTrue(caller.awaitTermination(5, TimeUnit.SECONDS));
        }
    }
}

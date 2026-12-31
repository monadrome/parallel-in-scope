// CONTRACT-TDD-009 | C-05 | A request respects registration lifetime and late registration.
package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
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
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0231")
class C0231AbortRegistrationLifetimeContractTest {
    @Test
    void cancellationOnlyRunsActionsWithinTheirTaskLifetime() throws Exception {
        ExecutorService executor = MoreExecutors.newDirectExecutorService();
        SettableFuture<Void> signal = SettableFuture.create();
        AtomicInteger exited = new AtomicInteger();
        AtomicInteger closed = new AtomicInteger();
        AtomicInteger late = new AtomicInteger();
        AtomicReference<Thread> lateThread = new AtomicReference<>();
        AtomicReference<Checkpoints.Registration> saved = new AtomicReference<>();
        CompletableFuture<Boolean> immediate = new CompletableFuture<>();
        ParId id = ParId.of("inline");
        TaskKey<String> member = TaskKey.named("member");
        TaskKey<String> terminal = TaskKey.named("terminal");

        try (ParRuntime runtime = ParRuntime.builder().register(id, executor).build()) {
            TaskGroupResult<String> result = runtime.group("lifetime", Duration.ofSeconds(10))
                    .cancelOn(signal)
                    .par(member, runtime.par(id), () -> {
                        saved.set(Checkpoints.onCancellation(exited::incrementAndGet));
                        return null;
                    })
                    .combine(terminal, runtime.par(id), values -> {
                        try {
                            Checkpoints.Registration registration = Checkpoints.onCancellation(closed::incrementAndGet);
                            registration.close();
                            registration.close();
                            signal.set(null);
                            Thread.interrupted();
                            assertThrows(LeanCancellationException.class, Checkpoints::checkpoint);
                            Thread registeringThread = Thread.currentThread();
                            try (Checkpoints.Registration after = Checkpoints.onCancellation(() -> {
                                lateThread.set(Thread.currentThread());
                                late.incrementAndGet();
                            })) {
                                immediate.complete(late.get() == 1 && lateThread.get() == registeringThread);
                            }
                        } catch (Throwable failure) {
                            immediate.completeExceptionally(failure);
                        } finally {
                            Thread.interrupted();
                        }
                        return "late value";
                    })
                    .runAll();

            assertTrue(immediate.get(3, TimeUnit.SECONDS));
            assertEquals(0, exited.get());
            assertEquals(0, closed.get());
            assertEquals(1, late.get());
            assertTrue(result.resultOf(member).successful());
            assertNull(result.resultOf(member).valueOrThrow());
            assertEquals(
                    CancellationReason.Kind.CANCELLED_BY_PARENT_SCOPE,
                    result.terminalResult().cancellationReason().kind());
        } finally {
            Checkpoints.Registration registration = saved.get();
            if (registration != null) {
                registration.close();
            }
            Thread.interrupted();
            executor.shutdownNow();
        }
    }
}

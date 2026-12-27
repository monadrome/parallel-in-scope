package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.common.util.concurrent.SettableFuture;
import io.github.monadrome.parallelinscope.CancellationReason;
import io.github.monadrome.parallelinscope.ImmediateResult;
import io.github.monadrome.parallelinscope.Par;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.ScopeLocal;
import io.github.monadrome.parallelinscope.ScopeTermination;
import io.github.monadrome.parallelinscope.TaskGroupResult;
import io.github.monadrome.parallelinscope.TaskKey;
import io.github.monadrome.parallelinscope.TaskTermination;
import java.time.Duration;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(value = 45, unit = TimeUnit.SECONDS)
@Tag("C-0165")
class C0165RequestCancellationRevokesGroupInputContractTest {
    @Test
    void cancellationReturnsAfterZeroGraceWithoutRevisingFrozenResults() throws Exception {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        ParRuntime runtime = null;
        SettableFuture<Void> cancellation = SettableFuture.create();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch exited = new CountDownLatch(1);
        ScopeLocal<String> input = ScopeLocal.named("owned-input");
        AtomicReference<String> inputSeen = new AtomicReference<>();
        AtomicBoolean requiredReadRevoked = new AtomicBoolean();
        AtomicBoolean optionalReadRevoked = new AtomicBoolean();

        try {
            ParId worker = ParId.of("worker");
            runtime = ParRuntime.builder().register(worker, executor).build();
            Par par = runtime.par(worker);
            TaskKey<Void> member = TaskKey.named("noncooperative");

            TaskGroupResult<Void> result = runtime.group("limited-cleanup", Duration.ofSeconds(20))
                    .binding(input, "owned")
                    .revokeBindingsOnClose()
                    .closeGrace(Duration.ZERO)
                    .cancelOn(cancellation)
                    .par(member, par, () -> {
                        try {
                            inputSeen.set(input.get());
                            entered.countDown();
                            cancellation.set(null);

                            long stop = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
                            boolean released = false;
                            while (!released && System.nanoTime() - stop < 0L) {
                                try {
                                    released = release.await(100, TimeUnit.MILLISECONDS);
                                } catch (InterruptedException ignored) {
                                    // Deliberately continue until the test releases us.
                                }
                            }

                            try {
                                input.get();
                            } catch (IllegalStateException expected) {
                                requiredReadRevoked.set(true);
                            }
                            try {
                                input.find();
                            } catch (IllegalStateException expected) {
                                optionalReadRevoked.set(true);
                            }
                            return null;
                        } finally {
                            exited.countDown();
                        }
                    })
                    .runAll();

            assertEquals(0L, entered.getCount());
            assertEquals("owned", inputSeen.get());
            assertTrue(cancellation.isDone());
            assertFalse(cancellation.isCancelled());

            assertEquals(ScopeTermination.Kind.CANCELLED, result.termination().kind());
            assertEquals(
                    CancellationReason.Kind.CANCELLED_BY_CALLER,
                    result.termination().cancellationReason().kind());
            ImmediateResult<Void> memberResult = result.resultOf(member);
            assertEquals(
                    TaskTermination.Kind.CANCELLED, memberResult.termination().kind());
            assertEquals(
                    CancellationReason.Kind.CANCELLED_BY_PARENT_SCOPE,
                    memberResult.cancellationReason().kind());
            assertEquals(Integer.valueOf(1), result.terminationKindCounts().get(TaskTermination.Kind.CANCELLED));
            assertThrows(CancellationException.class, result::orThrow);
            assertNull(result.terminalResult());

            assertFalse(result.executionExitConfirmed());
            assertEquals(1, result.unexitedExecutions().size());
            assertEquals(Integer.valueOf(1), result.unexitedExecutions().get(member.name()));
            assertFalse(result.members().containsKey(member.name()));

            release.countDown();
            assertTrue(exited.await(10, TimeUnit.SECONDS));
            assertTrue(requiredReadRevoked.get());
            assertTrue(optionalReadRevoked.get());

            assertFrozen(result, member, memberResult);
            executor.submit(() -> {}).get(10, TimeUnit.SECONDS);
            assertFrozen(result, member, memberResult);
        } finally {
            release.countDown();
            try {
                if (entered.getCount() == 0L) {
                    exited.await(10, TimeUnit.SECONDS);
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
            try {
                if (runtime != null) {
                    runtime.close();
                }
            } finally {
                executor.shutdownNow();
                try {
                    executor.awaitTermination(10, TimeUnit.SECONDS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
        }
    }

    private static void assertFrozen(
            TaskGroupResult<Void> result, TaskKey<Void> member, ImmediateResult<Void> memberResult) {
        assertFalse(result.executionExitConfirmed());
        assertEquals(Integer.valueOf(1), result.unexitedExecutions().get(member.name()));
        assertFalse(result.members().containsKey(member.name()));
        assertEquals(TaskTermination.Kind.CANCELLED, memberResult.termination().kind());
        assertEquals(
                CancellationReason.Kind.CANCELLED_BY_PARENT_SCOPE,
                result.resultOf(member).cancellationReason().kind());
        assertEquals(ScopeTermination.Kind.CANCELLED, result.termination().kind());
    }
}

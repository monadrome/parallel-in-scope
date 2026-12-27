package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.monadrome.parallelinscope.FailureCause;
import io.github.monadrome.parallelinscope.Par;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.ScopeTermination;
import io.github.monadrome.parallelinscope.TaskGroupResult;
import io.github.monadrome.parallelinscope.TaskKey;
import io.github.monadrome.parallelinscope.TaskTermination;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Tag("C-0171")
class C0171CombineFailureConvergenceContractTest {
    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void combineFailureFailsAggregateWhilePreservingSuccessfulMembersAndOriginalCause() throws Exception {
        ExecutorService memberExecutor = Executors.newFixedThreadPool(2);
        ExecutorService combineExecutor = Executors.newSingleThreadExecutor();
        ParRuntime runtime = null;
        CountDownLatch bothMembersEntered = new CountDownLatch(2);
        AtomicInteger leftRuns = new AtomicInteger();
        AtomicInteger rightRuns = new AtomicInteger();
        AtomicInteger combineRuns = new AtomicInteger();
        AtomicReference<Thread> combineThread = new AtomicReference<>();
        AtomicReference<Object> seenLeft = new AtomicReference<>();
        AtomicReference<Object> seenRight = new AtomicReference<>();
        TaskKey<Object> leftKey = TaskKey.named("left");
        TaskKey<Object> rightKey = TaskKey.named("right");
        TaskKey<String> combineKey = TaskKey.named("assemble");
        Object leftValue = new Object();
        Object rightValue = new Object();
        IllegalStateException businessFailure = new IllegalStateException("combine business failure");
        try {
            Future<Thread> designatedThreadProbe = combineExecutor.submit(Thread::currentThread);
            Thread designatedCombineThread = designatedThreadProbe.get(10, TimeUnit.SECONDS);

            ParId memberId = ParId.of("members");
            ParId combineId = ParId.of("combiner");
            runtime = ParRuntime.builder()
                    .register(memberId, memberExecutor)
                    .register(combineId, combineExecutor)
                    .build();
            Par memberPar = runtime.par(memberId);
            Par combinePar = runtime.par(combineId);

            TaskGroupResult<String> result = runtime.group("failed-combine", Duration.ofSeconds(30))
                    .par(leftKey, memberPar, () -> {
                        leftRuns.incrementAndGet();
                        bothMembersEntered.countDown();
                        if (!bothMembersEntered.await(10, TimeUnit.SECONDS)) {
                            throw new IllegalStateException("right member did not enter within the safety bound");
                        }
                        return leftValue;
                    })
                    .par(rightKey, memberPar, () -> {
                        rightRuns.incrementAndGet();
                        bothMembersEntered.countDown();
                        if (!bothMembersEntered.await(10, TimeUnit.SECONDS)) {
                            throw new IllegalStateException("left member did not enter within the safety bound");
                        }
                        return rightValue;
                    })
                    .combine(combineKey, combinePar, values -> {
                        combineRuns.incrementAndGet();
                        combineThread.set(Thread.currentThread());
                        seenLeft.set(values.valueOf(leftKey));
                        seenRight.set(values.valueOf(rightKey));
                        throw businessFailure;
                    })
                    .runAll();

            assertEquals(ScopeTermination.Kind.FAILED, result.termination().kind());
            assertSame(businessFailure, result.termination().failure());
            assertEquals(
                    FailureCause.Kind.USER_CODE_FAILURE,
                    result.termination().failureCause().kind());
            assertEquals(combineKey.name(), result.failedTaskName());
            assertEquals(combineKey.name(), result.termination().failedTask());
            assertTrue(result.failedTaskResult().isPresent());
            assertSame(businessFailure, result.failedTaskResult().get().throwable());

            assertFalse(result.valuesResult().successful());
            assertEquals(
                    TaskTermination.Kind.FAILED,
                    result.valuesResult().termination().kind());
            assertSame(businessFailure, result.valuesResult().throwable());
            assertNotNull(result.terminalResult());
            assertFalse(result.terminalResult().successful());
            assertSame(businessFailure, result.terminalResult().throwable());
            assertSame(businessFailure, result.resultOf(combineKey).throwable());

            assertTrue(result.resultOf(leftKey).successful());
            assertTrue(result.resultOf(rightKey).successful());
            assertSame(leftValue, result.resultOf(leftKey).valueOrThrow());
            assertSame(rightValue, result.resultOf(rightKey).valueOrThrow());
            assertSame(leftValue, seenLeft.get());
            assertSame(rightValue, seenRight.get());

            assertSame(businessFailure, assertThrows(IllegalStateException.class, result::valuesOrThrow));
            assertSame(businessFailure, assertThrows(IllegalStateException.class, result::orThrow));
            assertSame(businessFailure, assertThrows(IllegalStateException.class, result::terminalValueOrThrow));

            ExecutionException directTransport = assertThrows(
                    ExecutionException.class, () -> result.valuesResult().valueOrThrow());
            assertSame(businessFailure, directTransport.getCause());
            ExecutionException adaptedTransport = assertThrows(
                    ExecutionException.class,
                    () -> result.valuesResult().asFuture().get(10, TimeUnit.SECONDS));
            assertSame(businessFailure, adaptedTransport.getCause());

            assertSame(designatedCombineThread, combineThread.get());
            assertEquals(1, leftRuns.get());
            assertEquals(1, rightRuns.get());
            assertEquals(1, combineRuns.get());

            if (result.terminal() != null) {
                assertFalse(result.terminal().successful());
                assertSame(businessFailure, result.terminal().failure());
            }
        } finally {
            if (runtime != null) {
                runtime.close();
            }
            combineExecutor.shutdownNow();
            memberExecutor.shutdownNow();
        }
    }
}

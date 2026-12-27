package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.common.util.concurrent.SettableFuture;
import com.google.common.util.concurrent.Uninterruptibles;
import io.github.monadrome.parallelinscope.CancellationReason;
import io.github.monadrome.parallelinscope.Par;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.ScopeTermination;
import io.github.monadrome.parallelinscope.TaskGroupResult;
import io.github.monadrome.parallelinscope.TaskKey;
import io.github.monadrome.parallelinscope.TaskTermination;
import java.time.Duration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Tag("C-0172")
class C0172CallerCancellationLateExitContractTest {
    @Test
    @Timeout(value = 120, unit = TimeUnit.SECONDS)
    void callerCancellationReturnsWithHeldExecutionAndFreezesResultAfterLateExit() throws Exception {
        ExecutorService workerExecutor = Executors.newSingleThreadExecutor();
        ExecutorService controllerExecutor = Executors.newSingleThreadExecutor();
        ParRuntime runtime = null;
        SettableFuture<Void> callerSignal = SettableFuture.create();
        CountDownLatch memberEntered = new CountDownLatch(1);
        CountDownLatch releaseMember = new CountDownLatch(1);
        CountDownLatch memberExitedUserCode = new CountDownLatch(1);
        AtomicReference<Thread> workerThread = new AtomicReference<>();
        AtomicInteger memberRuns = new AtomicInteger();
        TaskKey<String> memberKey = TaskKey.named("held-member");
        try {
            ParId workerId = ParId.of("worker");
            runtime = ParRuntime.builder().register(workerId, workerExecutor).build();
            Par workerPar = runtime.par(workerId);

            Future<?> cancellationTrigger = controllerExecutor.submit(() -> {
                if (!memberEntered.await(15, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("member did not enter within the safety bound");
                }
                callerSignal.set(null);
                return null;
            });

            TaskGroupResult<Void> result = runtime.group("caller-cancelled", Duration.ofSeconds(60))
                    .closeGrace(Duration.ZERO)
                    .cancelOn(callerSignal)
                    .par(memberKey, workerPar, () -> {
                        memberRuns.incrementAndGet();
                        workerThread.set(Thread.currentThread());
                        memberEntered.countDown();
                        // Hold the execution across cancellation without restarting the safety bound on interrupt.
                        try {
                            if (!Uninterruptibles.awaitUninterruptibly(releaseMember, 30, TimeUnit.SECONDS)) {
                                throw new AssertionError("member release gate was not opened within the safety bound");
                            }
                        } finally {
                            memberExitedUserCode.countDown();
                        }
                        return "late-value";
                    })
                    .runAll();

            cancellationTrigger.get(10, TimeUnit.SECONDS);
            assertNotNull(workerThread.get());
            assertNotSame(Thread.currentThread(), workerThread.get());
            assertEquals(1L, memberExitedUserCode.getCount());

            assertEquals(ScopeTermination.Kind.CANCELLED, result.termination().kind());
            assertNotNull(result.termination().cancellationReason());
            assertEquals(
                    CancellationReason.Kind.CANCELLED_BY_CALLER,
                    result.termination().cancellationReason().kind());
            assertNull(result.termination().failure());
            assertNull(result.failedTaskName());
            assertFalse(result.failedTaskResult().isPresent());

            assertEquals(
                    TaskTermination.Kind.CANCELLED,
                    result.valuesResult().termination().kind());
            assertNotNull(result.valuesResult().cancellationReason());
            assertEquals(
                    CancellationReason.Kind.CANCELLED_BY_CALLER,
                    result.valuesResult().cancellationReason().kind());
            assertNotNull(result.valuesResult().throwable());
            assertThrows(CancellationException.class, result::valuesOrThrow);
            assertThrows(CancellationException.class, result::orThrow);

            assertTrue(callerSignal.isDone());
            assertFalse(callerSignal.isCancelled());
            assertNull(callerSignal.get(10, TimeUnit.SECONDS));

            assertFalse(result.executionExitConfirmed());
            assertEquals(1, result.unexitedExecutions().size());
            assertEquals(Integer.valueOf(1), result.unexitedExecutions().get(memberKey.name()));
            assertFalse(result.members().containsKey(memberKey.name()));
            assertEquals(
                    TaskTermination.Kind.CANCELLED,
                    result.resultOf(memberKey).termination().kind());

            ScopeTermination.Kind frozenKind = result.termination().kind();
            Throwable frozenThrowable = result.valuesResult().throwable();
            Map<String, Integer> frozenUnexited = new HashMap<>(result.unexitedExecutions());
            Set<String> frozenObservationNames = new HashSet<>(result.members().keySet());

            releaseMember.countDown();
            assertTrue(
                    memberExitedUserCode.await(30, TimeUnit.SECONDS),
                    "held member did not leave user code within the safety bound");

            // The finally latch alone precedes the worker's return and publication of its final observation.
            workerExecutor.submit(() -> {}).get(10, TimeUnit.SECONDS);

            assertEquals(frozenKind, result.termination().kind());
            assertSame(frozenThrowable, result.valuesResult().throwable());
            assertEquals(frozenUnexited, result.unexitedExecutions());
            assertEquals(frozenObservationNames, result.members().keySet());
            assertFalse(result.members().containsKey(memberKey.name()));
            assertFalse(result.executionExitConfirmed());
            assertEquals(
                    TaskTermination.Kind.CANCELLED,
                    result.resultOf(memberKey).termination().kind());
            assertThrows(CancellationException.class, result::valuesOrThrow);
            assertEquals(1, memberRuns.get());
        } finally {
            releaseMember.countDown();
            callerSignal.set(null);
            if (runtime != null) {
                runtime.close();
            }
            controllerExecutor.shutdownNow();
            workerExecutor.shutdownNow();
        }
    }
}

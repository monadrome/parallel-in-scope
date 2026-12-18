package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.common.util.concurrent.MoreExecutors;
import io.github.monadrome.parallelinscope.FailureCause;
import io.github.monadrome.parallelinscope.ImmediateResult;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.ScopeTermination;
import io.github.monadrome.parallelinscope.TaskGroupResult;
import io.github.monadrome.parallelinscope.TaskKey;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AutoClose;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0082")
class C0082GroupCombineCallerRunsContractTest {

    // JUnit also shuts down the pools if interruption cuts short an explicit cleanup wait.
    @AutoClose("shutdownNow")
    private ExecutorService elementExecutor;

    @AutoClose("shutdownNow")
    private ThreadPoolExecutor combinePool;

    // CONTRACT-TDD-003 C-03
    @Test
    public void candidate003callerRunsPoolCannotExecuteSuccessfulGroupsTerminalCombine() throws Exception {
        elementExecutor = MoreExecutors.newDirectExecutorService();
        combinePool = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS, new SynchronousQueue<Runnable>());
        combinePool.setRejectedExecutionHandler(new ThreadPoolExecutor.CallerRunsPolicy());
        ParRuntime runtime = null;
        CountDownLatch workerStarted = new CountDownLatch(1);
        CountDownLatch releaseWorker = new CountDownLatch(1);

        try {
            combinePool.execute(() -> {
                workerStarted.countDown();
                try {
                    releaseWorker.await(20, TimeUnit.SECONDS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
            });
            assertTrue(workerStarted.await(5, TimeUnit.SECONDS));

            ParId elementId = ParId.of("elements");
            ParId combineId = ParId.of("combine");
            runtime = ParRuntime.builder()
                    .register(elementId, elementExecutor)
                    .register(combineId, combinePool)
                    .defaultPar(elementId)
                    .build();

            TaskKey<Integer> member = TaskKey.named("member");
            TaskKey<Integer> terminal = TaskKey.named("terminal");
            AtomicInteger combineBodies = new AtomicInteger();

            TaskGroupResult<Integer> result = runtime.group("guarded-combine", Duration.ofSeconds(5))
                    .closeGrace(Duration.ofSeconds(1))
                    .par(member, runtime.par(elementId), () -> 7)
                    .combine(terminal, runtime.par(combineId), values -> {
                        combineBodies.incrementAndGet();
                        return 8;
                    })
                    .runAll();

            assertTrue(result.resultOf(member).successful());
            assertEquals(
                    Integer.valueOf(7), result.resultOf(member).termination().value());
            assertEquals(ScopeTermination.Kind.FAILED, result.termination().kind());
            assertNotNull(result.termination().failureCause());
            assertEquals(
                    FailureCause.Kind.SUBMISSION_REJECTED,
                    result.termination().failureCause().kind());

            ImmediateResult<Integer> terminalResult = result.terminalResult();
            assertNotNull(terminalResult);
            assertFalse(terminalResult.successful());
            assertNotNull(terminalResult.failureCause());
            assertEquals(
                    FailureCause.Kind.SUBMISSION_REJECTED,
                    terminalResult.failureCause().kind());
            assertEquals(0, combineBodies.get());
        } finally {
            releaseWorker.countDown();
            if (runtime != null) {
                runtime.close();
                runtime.awaitQuiescence(Duration.ofSeconds(5));
            }
            combinePool.shutdownNow();
            combinePool.awaitTermination(5, TimeUnit.SECONDS);
            elementExecutor.shutdownNow();
            elementExecutor.awaitTermination(5, TimeUnit.SECONDS);
        }
    }
}

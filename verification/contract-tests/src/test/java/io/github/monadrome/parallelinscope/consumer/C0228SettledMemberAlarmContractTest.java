// CONTRACT-TDD-004 | C-03 | A failed, settled member cannot time out its surviving group.
package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.common.util.concurrent.SettableFuture;
import io.github.monadrome.parallelinscope.CancellationReason;
import io.github.monadrome.parallelinscope.JoinPolicy;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.TaskGroupResult;
import io.github.monadrome.parallelinscope.TaskKey;
import io.github.monadrome.parallelinscope.TaskOptions;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0228")
class C0228SettledMemberAlarmContractTest {
    @Test
    void failedMemberLeavesAwaitAllSiblingLivePastItsOldBudget() throws Exception {
        CountDownLatch commandExited = new CountDownLatch(1);
        ThreadPoolExecutor worker =
                new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<Runnable>()) {
                    @Override
                    protected void afterExecute(Runnable command, Throwable failure) {
                        try {
                            super.afterExecute(command, failure);
                        } finally {
                            commandExited.countDown();
                        }
                    }
                };
        ExecutorService caller = Executors.newSingleThreadExecutor();
        SettableFuture<Integer> survivor = SettableFuture.create();
        IllegalStateException business = new IllegalStateException("business");
        AtomicInteger combines = new AtomicInteger();
        ParId id = ParId.of("worker");
        TaskKey<Integer> failed = TaskKey.named("failed");
        TaskKey<Integer> other = TaskKey.named("other");
        TaskKey<Integer> terminal = TaskKey.named("terminal");

        try (ParRuntime runtime = ParRuntime.builder().register(id, worker).build()) {
            Future<TaskGroupResult<Integer>> invocation =
                    caller.submit(() -> runtime.group("group", Duration.ofSeconds(15))
                            .joinPolicy(JoinPolicy.AWAIT_ALL)
                            .adopt(other, survivor)
                            .par(failed, runtime.par(id), TaskOptions.timeout(Duration.ofSeconds(1)), () -> {
                                throw business;
                            })
                            .combine(terminal, runtime.par(id), values -> combines.incrementAndGet())
                            .runAll());

            assertTrue(commandExited.await(5, TimeUnit.SECONDS));
            assertThrows(TimeoutException.class, () -> survivor.get(1200, TimeUnit.MILLISECONDS));
            assertTrue(survivor.set(42));
            TaskGroupResult<Integer> result = invocation.get(5, TimeUnit.SECONDS);
            assertSame(business, result.resultOf(failed).throwable());
            assertSame(business, result.termination().failure());
            assertEquals(Integer.valueOf(42), result.resultOf(other).valueOrThrow());
            assertEquals(
                    CancellationReason.Kind.ABORTED_BY_FAIL_FAST,
                    result.terminalResult().cancellationReason().kind());
            assertEquals(0, combines.get());
        } finally {
            survivor.set(0);
            caller.shutdownNow();
            worker.shutdownNow();
            assertTrue(caller.awaitTermination(5, TimeUnit.SECONDS));
            assertTrue(worker.awaitTermination(5, TimeUnit.SECONDS));
        }
    }
}

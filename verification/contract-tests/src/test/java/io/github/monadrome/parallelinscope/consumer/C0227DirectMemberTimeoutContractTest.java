// CONTRACT-TDD-003 | C-03 | A shorter member deadline stops an AWAIT_ALL group.
package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.common.util.concurrent.ForwardingListenableFuture;
import com.google.common.util.concurrent.SettableFuture;
import io.github.monadrome.parallelinscope.CancellationReason;
import io.github.monadrome.parallelinscope.Checkpoints;
import io.github.monadrome.parallelinscope.JoinPolicy;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.TaskGroupResult;
import io.github.monadrome.parallelinscope.TaskKey;
import io.github.monadrome.parallelinscope.TaskOptions;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0227")
class C0227DirectMemberTimeoutContractTest {
    @Test
    void memberExpiryCancelsAdoptionAndPreventsCombineHandoff() throws Exception {
        ExecutorService worker = Executors.newSingleThreadExecutor();
        AtomicInteger handoffs = new AtomicInteger();
        ThreadPoolExecutor terminal =
                new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<Runnable>()) {
                    @Override
                    public void execute(Runnable command) {
                        handoffs.incrementAndGet();
                        super.execute(command);
                    }
                };
        SettableFuture<Integer> source = SettableFuture.create();
        CompletableFuture<Boolean> attempted = new CompletableFuture<>();
        ForwardingListenableFuture<Integer> adopted =
                new ForwardingListenableFuture.SimpleForwardingListenableFuture<Integer>(source) {
                    @Override
                    public boolean cancel(boolean interrupt) {
                        attempted.complete(interrupt);
                        return super.cancel(interrupt);
                    }
                };
        ParId workId = ParId.of("work");
        ParId terminalId = ParId.of("terminal");
        TaskKey<Integer> pending = TaskKey.named("pending");
        TaskKey<Integer> shortTask = TaskKey.named("short");
        TaskKey<Integer> combine = TaskKey.named("combine");

        try (ParRuntime runtime = ParRuntime.builder()
                .register(workId, worker)
                .register(terminalId, terminal)
                .build()) {
            TaskGroupResult<Integer> result = runtime.group("group", Duration.ofSeconds(12))
                    .joinPolicy(JoinPolicy.AWAIT_ALL)
                    .closeGrace(Duration.ofSeconds(2))
                    .adopt(pending, adopted)
                    .par(shortTask, runtime.par(workId), TaskOptions.timeout(Duration.ofMillis(750)), () -> {
                        Checkpoints.checkSleep(Duration.ofSeconds(5));
                        return 1;
                    })
                    .combine(combine, runtime.par(terminalId), values -> 2)
                    .runAll();

            assertTrue(
                    result.endTimeNanos() - result.deadlineNanos() < 0,
                    "The group must converge before its longer deadline");
            assertEquals(
                    CancellationReason.Kind.DEADLINE_EXCEEDED,
                    result.termination().cancellationReason().kind());
            assertEquals(
                    CancellationReason.Kind.DEADLINE_EXCEEDED,
                    result.resultOf(shortTask).cancellationReason().kind());
            assertEquals(
                    CancellationReason.Kind.DEADLINE_EXCEEDED,
                    result.resultOf(pending).cancellationReason().kind());
            assertEquals(
                    CancellationReason.Kind.DEADLINE_EXCEEDED,
                    result.terminalResult().cancellationReason().kind());
            assertTrue(attempted.get(3, TimeUnit.SECONDS));
            assertTrue(source.isCancelled());
            assertEquals(0, handoffs.get());
        } finally {
            source.set(0);
            worker.shutdownNow();
            terminal.shutdownNow();
            assertTrue(worker.awaitTermination(5, TimeUnit.SECONDS));
            assertTrue(terminal.awaitTermination(5, TimeUnit.SECONDS));
        }
    }
}

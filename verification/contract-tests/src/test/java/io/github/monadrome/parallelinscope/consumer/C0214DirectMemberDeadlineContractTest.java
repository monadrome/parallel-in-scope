package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.common.util.concurrent.MoreExecutors;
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
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0214")
class C0214DirectMemberDeadlineContractTest {
    @Test
    void shortMemberDeadlineCancelsUnfinishedSiblingUnderBothPolicies() {
        ExecutorService direct = MoreExecutors.newDirectExecutorService();
        ParId id = ParId.of("direct");
        try (ParRuntime runtime = ParRuntime.builder().register(id, direct).build()) {
            for (JoinPolicy policy : JoinPolicy.values()) {
                SettableFuture<Integer> pending = SettableFuture.create();
                AtomicInteger combines = new AtomicInteger();
                TaskKey<Integer> slow = TaskKey.named("slow");
                TaskKey<Integer> sibling = TaskKey.named("sibling");
                TaskKey<Integer> combine = TaskKey.named("combine");
                try {
                    TaskGroupResult<Integer> result = runtime.group("member", Duration.ofSeconds(12))
                            .joinPolicy(policy)
                            .adopt(sibling, pending)
                            .par(slow, runtime.par(id), TaskOptions.timeout(Duration.ofMillis(500)), () -> {
                                Checkpoints.checkSleep(Duration.ofSeconds(3));
                                return 1;
                            })
                            .combine(combine, runtime.par(id), v -> combines.incrementAndGet())
                            .runAll();
                    assertEquals(
                            CancellationReason.Kind.DEADLINE_EXCEEDED,
                            result.termination().cancellationReason().kind());
                    assertEquals(
                            CancellationReason.Kind.DEADLINE_EXCEEDED,
                            result.resultOf(slow).cancellationReason().kind());
                    assertEquals(
                            CancellationReason.Kind.DEADLINE_EXCEEDED,
                            result.resultOf(sibling).cancellationReason().kind());
                    assertEquals(
                            CancellationReason.Kind.DEADLINE_EXCEEDED,
                            result.terminalResult().cancellationReason().kind());
                    assertTrue(pending.isCancelled());
                    assertEquals(0, combines.get());
                    assertTrue(
                            result.endTimeNanos() - result.startTimeNanos()
                                    < Duration.ofSeconds(10).toNanos(),
                            "Only the group deadline fired");
                } finally {
                    pending.set(0);
                }
            }
        } finally {
            direct.shutdownNow();
            Thread.interrupted();
        }
    }
}

package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.common.util.concurrent.MoreExecutors;
import io.github.monadrome.parallelinscope.CancellationReason;
import io.github.monadrome.parallelinscope.Checkpoints;
import io.github.monadrome.parallelinscope.Par;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.TaskBatchResult;
import io.github.monadrome.parallelinscope.TaskGroupResult;
import io.github.monadrome.parallelinscope.TaskKey;
import java.time.Duration;
import java.util.Collections;
import java.util.concurrent.ExecutorService;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0215")
class C0215InnerTimeoutIsolationContractTest {
    @Test
    void enclosingMemberCanContinueAfterInnerExpiry() {
        ExecutorService direct = MoreExecutors.newDirectExecutorService();
        ParId id = ParId.of("direct");
        try (ParRuntime runtime = ParRuntime.builder().register(id, direct).build()) {
            Par par = runtime.par(id);
            TaskKey<CancellationReason.Kind> member = TaskKey.named("handle");
            TaskKey<Boolean> terminal = TaskKey.named("continue");
            TaskGroupResult<Boolean> result = runtime.group("outer", Duration.ofSeconds(12))
                    .par(member, par, () -> {
                        TaskBatchResult<Integer> inner = par.batch("inner", Duration.ofMillis(400))
                                .map(Collections.singletonList(1), x -> {
                                    Checkpoints.checkSleep(Duration.ofSeconds(2));
                                    return x;
                                })
                                .runAll();
                        Checkpoints.checkpoint();
                        return inner.termination().cancellationReason().kind();
                    })
                    .combine(
                            terminal,
                            par,
                            values -> values.valueOf(member) == CancellationReason.Kind.DEADLINE_EXCEEDED
                                    && Checkpoints.remaining().get().compareTo(Duration.ZERO) > 0)
                    .runAll();
            assertEquals(Boolean.TRUE, result.terminalValueOrThrow());
            assertTrue(result.termination().successful());
        } finally {
            direct.shutdownNow();
            Thread.interrupted();
        }
    }
}

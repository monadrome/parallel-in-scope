package io.github.monadrome.parallelinscope.consumer;

import static io.github.monadrome.parallelinscope.CancellationReason.Kind.DEADLINE_EXCEEDED;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.common.util.concurrent.SettableFuture;
import io.github.monadrome.parallelinscope.Checkpoints;
import io.github.monadrome.parallelinscope.JoinPolicy;
import io.github.monadrome.parallelinscope.TaskGroupResult;
import io.github.monadrome.parallelinscope.TaskKey;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0202")
class C0202HandledChildExpiryContractTest extends DeadlineScopeFixture {
    @Test
    void handledNestedExpiryDoesNotStopTheOuterMember() throws Exception {
        TaskKey<TaskGroupResult<Void>> childKey = TaskKey.named("child");
        TaskGroupResult<Integer> parent = bounded(workers.submit(() -> runtime.group("independent", LONG)
                .par(childKey, inline, () -> {
                    TaskGroupResult<Void> child = runtime.group("short", SHORT)
                            .joinPolicy(JoinPolicy.AWAIT_ALL)
                            .adopt(FIRST, SettableFuture.<Integer>create())
                            .runAll();
                    Checkpoints.checkpoint();
                    return child;
                })
                .combine(TOTAL, inline, values -> 7)
                .runAll()));
        assertEquals(Integer.valueOf(7), parent.terminalValueOrThrow());
        TaskGroupResult<Void> child = parent.resultOf(childKey).valueOrThrow();
        cancelled(child.termination(), DEADLINE_EXCEEDED);
        cancelled(child.resultOf(FIRST), DEADLINE_EXCEEDED);
        assertTrue(child.deadlineNanos() < parent.deadlineNanos());
    }
}

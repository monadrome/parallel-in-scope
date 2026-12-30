package io.github.monadrome.parallelinscope.consumer;

import static io.github.monadrome.parallelinscope.CancellationReason.Kind.DEADLINE_EXCEEDED;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.common.util.concurrent.SettableFuture;
import io.github.monadrome.parallelinscope.Checkpoints;
import io.github.monadrome.parallelinscope.JoinPolicy;
import io.github.monadrome.parallelinscope.LeanCancellationException;
import io.github.monadrome.parallelinscope.TaskGroupResult;
import io.github.monadrome.parallelinscope.TaskOptions;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0199")
class C0199ShortMemberRequestContractTest extends DeadlineScopeFixture {
    @Test
    void shorterDirectTimeoutReachesTheGroupBeforeTheMemberCanRequestCancellation() throws Exception {
        for (JoinPolicy policy : JoinPolicy.values()) {
            SettableFuture<Integer> request = SettableFuture.create();
            SettableFuture<Integer> sibling = SettableFuture.create();
            AtomicBoolean responded = new AtomicBoolean();
            TaskGroupResult<Integer> result = bounded(workers.submit(() -> runtime.group("short-member", LONG)
                    .joinPolicy(policy)
                    .cancelOn(request)
                    .adopt(FIRST, sibling)
                    .par(SECOND, inline, TaskOptions.timeout(SHORT), () -> {
                        try {
                            Checkpoints.checkSleep(LONG);
                        } catch (LeanCancellationException expired) {
                            responded.set(request.set(1));
                            throw expired;
                        }
                        return 2;
                    })
                    .combine(TOTAL, inline, values -> 3)
                    .runAll()));
            assertTrue(responded.get());
            cancelled(result.termination(), DEADLINE_EXCEEDED);
            cancelled(result.resultOf(FIRST), DEADLINE_EXCEEDED);
            cancelled(result.resultOf(SECOND), DEADLINE_EXCEEDED);
            cancelled(result.terminalResult(), DEADLINE_EXCEEDED);
            assertTrue(sibling.isCancelled());
            assertTrue(result.deadlineNanos() - result.startTimeNanos() > GUARD.toNanos());
        }
    }
}

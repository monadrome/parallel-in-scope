package io.github.monadrome.parallelinscope.consumer;

import static io.github.monadrome.parallelinscope.CancellationReason.Kind.DEADLINE_EXCEEDED;
import static java.util.Arrays.asList;

import io.github.monadrome.parallelinscope.BatchRaceResult;
import io.github.monadrome.parallelinscope.Checkpoints;
import io.github.monadrome.parallelinscope.LeanCancellationException;
import io.github.monadrome.parallelinscope.TaskGroupResult;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0195")
class C0195ExpiredInheritedRaceContractTest extends DeadlineScopeFixture {
    @Test
    void aLateRaceOnAnExpiredPathCannotAcquireANewBudget() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        AtomicReference<BatchRaceResult<Integer>> nested = new AtomicReference<>();
        TaskGroupResult<Void> parent = bounded(workers.submit(() -> runtime.group("parent", SHORT)
                .par(FIRST, inline, () -> {
                    try {
                        Checkpoints.checkSleep(LONG);
                    } catch (LeanCancellationException expired) {
                        nested.set(inline.batchInheriting("late")
                                .map(asList(1, 2, 3), x -> calls.incrementAndGet())
                                .raceK(3));
                        throw expired;
                    }
                    return 1;
                })
                .runAll()));
        cancelled(parent.termination(), DEADLINE_EXCEEDED);
        cancelled(parent.resultOf(FIRST), DEADLINE_EXCEEDED);
        assertExpiredBeforeEntry(nested.get(), calls);
    }
}

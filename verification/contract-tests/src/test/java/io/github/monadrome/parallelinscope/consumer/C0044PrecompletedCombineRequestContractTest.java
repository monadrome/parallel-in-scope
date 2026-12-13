package io.github.monadrome.parallelinscope.consumer;

import static io.github.monadrome.parallelinscope.CancellationReason.Kind.CANCELLED_BY_CALLER;
import static io.github.monadrome.parallelinscope.CancellationReason.Kind.CANCELLED_BY_PARENT_SCOPE;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.google.common.util.concurrent.SettableFuture;
import io.github.monadrome.parallelinscope.BatchCombinedResult;
import io.github.monadrome.parallelinscope.Par;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.TaskGroupResult;
import io.github.monadrome.parallelinscope.TaskKey;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** Each completed request state prevents inline batch and group work, including both terminal combines. */
@Tag("C-0044")
class C0044PrecompletedCombineRequestContractTest extends WindowFixture {

    @Test
    void completedSourcesStopInlineTasksAndCombines() {
        ParRuntime runtime = runtime(direct);
        Par par = runtime.defaultPar();
        AtomicInteger entered = new AtomicInteger();
        for (int mode = 0; mode < 3; mode++) {
            SettableFuture<Integer> signal = SettableFuture.create();
            if (mode == 0) {
                signal.set(1);
            } else if (mode == 1) {
                signal.setException(new IllegalStateException("source"));
            } else {
                signal.cancel(false);
            }
            BatchCombinedResult<Integer, Integer> batch = par.mapAndCombine(
                    List.of(1),
                    i -> entered.incrementAndGet(),
                    options(1).cancelOn(signal),
                    par,
                    values -> entered.incrementAndGet());
            cancelled(batch.termination(), CANCELLED_BY_CALLER);
            cancelled(batch.batchResult().results().get(0), CANCELLED_BY_PARENT_SCOPE);
            cancelled(batch.terminalResult(), CANCELLED_BY_PARENT_SCOPE);
            sameObservation(batch.terminalResult(), batch.terminal());

            TaskGroupResult<Integer> group = runtime.group("group", BUDGET)
                    .cancelOn(signal)
                    .par(TaskKey.<Integer>named("member"), par, entered::incrementAndGet)
                    .combine(TaskKey.<Integer>named("terminal"), par, values -> entered.incrementAndGet())
                    .runAll();
            cancelled(group.termination(), CANCELLED_BY_CALLER);
            cancelled(group.resultAt(0), CANCELLED_BY_PARENT_SCOPE);
            cancelled(group.terminalResult(), CANCELLED_BY_PARENT_SCOPE);
            sameObservation(group.resultAt(0), group.members().get("member"));
            sameObservation(group.terminalResult(), group.terminal());
        }
        assertEquals(0, entered.get());
    }
}

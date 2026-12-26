package io.github.monadrome.parallelinscope.consumer;

import static io.github.monadrome.parallelinscope.CancellationReason.Kind.CANCELLED_BY_CALLER;
import static io.github.monadrome.parallelinscope.CancellationReason.Kind.CANCELLED_BY_PARENT_SCOPE;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.google.common.util.concurrent.SettableFuture;
import io.github.monadrome.parallelinscope.Par;
import io.github.monadrome.parallelinscope.TaskBatchResult;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** A request completed inside the first handoff stops user entry and any further submissions. */
@Tag("C-0043")
class C0043RequestDuringHandoffContractTest extends WindowFixture {

    @Test
    void inFlightHandoffCannotRunAfterRequest() throws Exception {
        SettableFuture<Void> signal = SettableFuture.create();
        AtomicInteger attempts = new AtomicInteger();
        AtomicInteger starts = new AtomicInteger();
        Par par = runtime(executor(command -> {
                    attempts.incrementAndGet();
                    signal.set(null);
                    command.run();
                }))
                .defaultPar();
        TaskBatchResult<Integer> result = par.batch(options(1).cancelOn(signal))
                .map(List.of(0, 1, 2), i -> starts.incrementAndGet())
                .runAll();
        assertEquals(1, attempts.get());
        assertEquals(0, starts.get());
        cancelled(result.termination(), CANCELLED_BY_CALLER);
        assertEquals(3, result.results().size());
        for (int i = 0; i < 3; i++) {
            cancelled(result.results().get(i), CANCELLED_BY_PARENT_SCOPE);
            sameObservation(result.results().get(i), result.completions().get(i));
        }
    }
}

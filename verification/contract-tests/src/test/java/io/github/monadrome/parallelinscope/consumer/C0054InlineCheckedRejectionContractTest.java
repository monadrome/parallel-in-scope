package io.github.monadrome.parallelinscope.consumer;

import io.github.monadrome.parallelinscope.TaskBatchResult;
import java.io.IOException;
import java.util.List;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** An inline success survives a checked refusal of the next handoff. */
@Tag("C-0054")
class C0054InlineCheckedRejectionContractTest extends StoppedBatchFixture {

    @Test
    void inlineCompletionThenCheckedRejection() throws Exception {
        executor.inline = true;
        executor.reject(1, new IOException());
        exercise(1, par -> {
            TaskBatchResult<Integer> batch = finish(map(par, options(1), false));
            succeeded(batch.results().get(0), 0);
            rejected(batch, 1);
            confirmed(batch, List.of(0));
            effects(2, List.of(0));
        });
    }
}

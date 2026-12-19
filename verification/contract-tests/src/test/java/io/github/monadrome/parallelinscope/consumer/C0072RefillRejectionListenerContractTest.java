package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import io.github.monadrome.parallelinscope.TaskBatchResult;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** A completed value survives refill when both the executor and its listener throw. The suffix and aggregate reads retain the handoff error. */
@Tag("C-0072")
class C0072RefillRejectionListenerContractTest extends BatchRejectionFixture {

    @Test
    void rc02RefillRejectionSurvivesThrowingListenerAndPreservesSuccess() {
        assertTimeoutPreemptively(WATCHDOG, () -> {
            AssertionError rejection = new AssertionError("refill handoff");
            RejectingExecutor executor = new RejectingExecutor(1, rejection, true);
            List<Integer> mapped = new CopyOnWriteArrayList<>();

            TaskBatchResult<Integer> batch = map(executor, options(), index -> {
                mapped.add(index);
                return index + 40;
            });

            assertEquals(Arrays.asList(0), mapped);
            assertEquals(2, executor.attempts.get());
            assertRejectedSuffix(batch, 1, rejection);
            assertEquals(Integer.valueOf(40), batch.results().get(0).valueOrThrow());
            assertSelectedFailure(batch, batch.results().get(1).throwable());
            executor.verifyListenerRan();
        });
    }
}

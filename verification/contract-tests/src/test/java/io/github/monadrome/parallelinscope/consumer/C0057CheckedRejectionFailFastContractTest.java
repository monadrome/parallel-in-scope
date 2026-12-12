package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.monadrome.parallelinscope.CancellationReason;
import io.github.monadrome.parallelinscope.TaskBatchResult;
import java.io.IOException;
import java.util.List;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** Fail-fast preserves the completed result and prevents the queued sibling from starting. */
@Tag("C-0057")
class C0057CheckedRejectionFailFastContractTest extends StoppedBatchFixture {

    @Test
    void failFastCancelsOnlyUnfinishedPrefix() throws Exception {
        executor.reject(2, new IOException());
        exercise(2, par -> {
            Future<TaskBatchResult<Integer>> call = map(par, options(2), false);
            Runnable first = executor.takeAccepted();
            finish(dispatch(executor.takeAccepted()));
            executor.awaitRejection();
            TaskBatchResult<Integer> batch = finish(call);
            int success = entered.get(0);
            assertTrue(success == 0 || success == 1);
            cancelled(batch.results().get(1 - success), CancellationReason.Kind.ABORTED_BY_FAIL_FAST);
            succeeded(batch.results().get(success), success);
            rejected(batch, 2);
            confirmed(batch, List.of(success));
            finish(dispatch(first));
            effects(3, List.of(success));
        });
    }
}

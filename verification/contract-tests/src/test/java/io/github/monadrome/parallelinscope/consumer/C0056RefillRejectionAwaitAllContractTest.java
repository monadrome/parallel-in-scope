package io.github.monadrome.parallelinscope.consumer;

import io.github.monadrome.parallelinscope.JoinPolicy;
import io.github.monadrome.parallelinscope.TaskBatchResult;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** A late success preserves the rejected suffix even when the refill failure cannot be rendered. */
@Tag("C-0056")
class C0056RefillRejectionAwaitAllContractTest extends StoppedBatchFixture {

    @Test
    void lateSuccessCannotReopenRejectedRefill() throws Exception {
        executor.reject(2, unprintable());
        exercise(2, par -> {
            Future<TaskBatchResult<Integer>> call = map(par, options(2).joinPolicy(JoinPolicy.AWAIT_ALL), false);
            Runnable first = executor.takeAccepted();
            finish(dispatch(executor.takeAccepted()));
            executor.awaitRejection();
            finish(dispatch(first));
            awaitAllRejection(finish(call));
        });
    }
}

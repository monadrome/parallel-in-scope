package io.github.monadrome.parallelinscope.consumer;

import io.github.monadrome.parallelinscope.JoinPolicy;
import io.github.monadrome.parallelinscope.TaskBatchResult;
import java.io.IOException;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** Await-all lets both accepted commands run after the initial window reaches a refusal. */
@Tag("C-0055")
class C0055InitialRejectionAwaitAllContractTest extends StoppedBatchFixture {

    @Test
    void initialRejectionLeavesAcceptedCommandsRunnable() throws Exception {
        executor.reject(2, new IOException());
        exercise(3, par -> {
            Future<TaskBatchResult<Integer>> call = map(par, options(3).joinPolicy(JoinPolicy.AWAIT_ALL), false);
            Runnable first = executor.takeAccepted();
            Runnable second = executor.takeAccepted();
            executor.awaitRejection();
            finish(dispatch(second));
            finish(dispatch(first));
            TaskBatchResult<Integer> batch = finish(call);
            awaitAllRejection(batch);
        });
    }
}

package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import io.github.monadrome.parallelinscope.FailureCause;
import io.github.monadrome.parallelinscope.ImmediateResult;
import io.github.monadrome.parallelinscope.JoinPolicy;
import io.github.monadrome.parallelinscope.TaskBatchResult;
import io.github.monadrome.parallelinscope.TaskTermination;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.RejectedExecutionException;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** AWAIT_ALL preserves the first mapper failure in every aggregate read while each rejected position retains the later handoff cause. */
@Tag("C-0073")
class C0073MapperFailureBeforeRejectionContractTest extends BatchRejectionFixture {

    @Test
    void rc03AwaitAllSelectsEarlierMapperFailureAfterRefillRejection() {
        assertTimeoutPreemptively(WATCHDOG, () -> {
            RejectedExecutionException rejection = new RejectedExecutionException("refill");
            IllegalStateException mapperFailure = new IllegalStateException("element zero");
            RejectingExecutor executor = new RejectingExecutor(1, rejection, false);
            List<Integer> mapped = new CopyOnWriteArrayList<>();

            TaskBatchResult<Integer> batch = map(executor, options().joinPolicy(JoinPolicy.AWAIT_ALL), index -> {
                mapped.add(index);
                throw mapperFailure;
            });

            assertEquals(Arrays.asList(0), mapped);
            assertEquals(2, executor.attempts.get());
            assertRejectedSuffix(batch, 1, rejection);
            ImmediateResult<Integer> first = batch.results().get(0);
            assertEquals(TaskTermination.Kind.FAILED, first.termination().kind());
            assertEquals(
                    FailureCause.Kind.USER_CODE_FAILURE, first.failureCause().kind());
            assertSelectedFailure(batch, mapperFailure);
        });
    }
}

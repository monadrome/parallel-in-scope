package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

import io.github.monadrome.parallelinscope.CancellationReason;
import io.github.monadrome.parallelinscope.FailureCause;
import io.github.monadrome.parallelinscope.ImmediateResult;
import io.github.monadrome.parallelinscope.JoinPolicy;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.ScopeTermination;
import io.github.monadrome.parallelinscope.TaskBatchResult;
import io.github.monadrome.parallelinscope.TaskTermination;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** A refill failure preserves the earlier success and user exception and stops further handoffs. */
@Tag("C-0068")
class C0068FailFastRefillHandoffsContractTest extends InlineHandoffFixture {

    @Test
    void wc03FailFastOnRefillPreservesUserExceptionAndStopsFurtherHandoffs() throws Exception {
        Probe executor = new Probe(false);
        Thread caller = Thread.currentThread();
        List<Integer> entries = new CopyOnWriteArrayList<>();
        CancellationException failure = new CancellationException("raised by mapper");
        try (ParRuntime rt = runtime(executor)) {
            TaskBatchResult<Integer> batch = rt.defaultPar()
                    .map(
                            INPUT,
                            value -> {
                                entries.add(value);
                                if (value == 1) {
                                    throw failure;
                                }
                                return value;
                            },
                            options("refill-failure", 1).joinPolicy(JoinPolicy.FAIL_FAST));

            assertEquals(2, executor.handoffs.size());
            assertSame(caller, executor.handoffs.get(0));
            assertEquals(Arrays.asList(0, 1), entries);
            assertEquals(ScopeTermination.Kind.FAILED, batch.termination().kind());
            assertEquals(INPUT.size(), batch.results().size());
            assertEquals(Integer.valueOf(0), batch.results().get(0).valueOrThrow());
            ImmediateResult<Integer> deciding = batch.results().get(1);
            assertEquals(TaskTermination.Kind.FAILED, deciding.termination().kind());
            assertEquals(
                    FailureCause.Kind.USER_CODE_FAILURE, deciding.failureCause().kind());
            assertSame(failure, deciding.failureCause().cause());
            for (int i = 2; i < INPUT.size(); i++) {
                ImmediateResult<Integer> sibling = batch.results().get(i);
                assertEquals(
                        TaskTermination.Kind.CANCELLED, sibling.termination().kind());
                assertEquals(
                        CancellationReason.Kind.ABORTED_BY_FAIL_FAST,
                        sibling.cancellationReason().kind());
            }
        } finally {
            executor.shutdownNow();
        }
    }
}

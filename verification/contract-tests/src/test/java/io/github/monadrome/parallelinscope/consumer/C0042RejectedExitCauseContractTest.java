package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

import io.github.monadrome.parallelinscope.FailureCause;
import io.github.monadrome.parallelinscope.ImmediateResult;
import io.github.monadrome.parallelinscope.Par;
import io.github.monadrome.parallelinscope.TaskBatchResult;
import io.github.monadrome.parallelinscope.TaskTermination;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** Every rejected position preserves the executor cause and its own failure identity in the exit observation. */
@Tag("C-0042")
class C0042RejectedExitCauseContractTest extends WindowFixture {

    @Test
    void initialAndRefillRejectionFreezeSuffix() throws Exception {
        for (int rejectAt : List.of(0, 1)) {
            BlockingQueue<Runnable> handoffs = new LinkedBlockingQueue<>();
            AtomicInteger attempts = new AtomicInteger();
            RejectedExecutionException original = new RejectedExecutionException("declined");
            Par par = runtime(executor(command -> {
                        if (attempts.getAndIncrement() == rejectAt) {
                            throw original;
                        }
                        handoffs.add(command);
                    }))
                    .defaultPar();
            Future<TaskBatchResult<Integer>> call = caller.submit(
                    () -> par.batch(options(1)).map(List.of(0, 1, 2, 3), i -> i).runAll());
            if (rejectAt == 1) {
                next(handoffs).run();
            }
            TaskBatchResult<Integer> result = get(call);
            assertEquals(4, result.results().size());
            assertEquals(rejectAt + 1, attempts.get());
            if (rejectAt == 1) {
                assertEquals(Integer.valueOf(0), result.results().get(0).valueOrThrow());
            }
            for (int i = rejectAt; i < 4; i++) {
                ImmediateResult<?> failed = result.results().get(i);
                assertEquals(TaskTermination.Kind.FAILED, failed.termination().kind());
                assertEquals(
                        FailureCause.Kind.SUBMISSION_REJECTED,
                        failed.failureCause().kind());
                Throwable cause = failed.failureCause().cause();
                assertSame(original, cause.getCause());
                sameObservation(failed, result.completions().get(i));
            }
        }
    }
}

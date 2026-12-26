package verification;

import io.github.monadrome.parallelinscope.BatchOptions;
import io.github.monadrome.parallelinscope.ExecutorWaitReport;
import io.github.monadrome.parallelinscope.ImmediateResult;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.SubmissionAwareBlockingQueue;
import io.github.monadrome.parallelinscope.TaskOptions;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** In 0.6.0 the child asks the queue adapter to refuse buffering. */
public final class Before {
    public static void main(String[] args) throws Exception {
        TaskOptions parent = TaskOptions.inheritTimeout().rejectEnqueue(false);
        BatchOptions child = BatchOptions.inheritTimeout("child").rejectEnqueue(true);
        if (parent.rejectEnqueue() || !child.rejectEnqueue()) {
            throw new AssertionError("expected only the child to refuse enqueueing");
        }
        ThreadPoolExecutor pool = new ThreadPoolExecutor(
                1, 1, 0, TimeUnit.SECONDS, new SubmissionAwareBlockingQueue<>(1), new ThreadPoolExecutor.AbortPolicy());
        try (ParRuntime runtime = ParRuntime.builder().register(Admission.POOL, pool).build()) {
            ImmediateResult<Integer> result = Admission.nested(
                    runtime, parent, (par, inputs, mapper) -> par.map(inputs, mapper, child));
            Admission.checkRejection(result, result.failure());
            ExecutorWaitReport report = runtime.executorWaitReport();
            if (report.cyclicComponents().size() != 1) {
                throw new AssertionError("expected one self-dependency, got " + report);
            }
        } finally {
            pool.shutdownNow();
        }
    }
}

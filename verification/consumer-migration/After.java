package verification;

import io.github.monadrome.parallelinscope.ExecutorDependencyReport;
import io.github.monadrome.parallelinscope.ImmediateResult;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.TaskOptions;
import java.util.Collections;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** Direct handoff applies to every submission to this pool. */
public final class After {
    public static void main(String[] args) throws Exception {
        TaskOptions parent = TaskOptions.inheritTimeout();
        ThreadPoolExecutor pool = new ThreadPoolExecutor(
                1, 1, 0, TimeUnit.SECONDS, new SynchronousQueue<>(), new ThreadPoolExecutor.AbortPolicy());
        try (ParRuntime runtime = ParRuntime.builder().register(Admission.POOL, pool).build()) {
            ImmediateResult<Integer> result = Admission.nested(
                    runtime, parent, (par, inputs, mapper) -> par.batchInheriting("child")
                            .map(inputs, mapper)
                            .runAll());
            Admission.checkRejection(result, result.throwable());
            ExecutorDependencyReport report = runtime.executorDependencyReport();
            if (report.cyclicComponents().size() != 1 || report.dependencies().size() != 1) {
                throw new AssertionError("expected one self-dependency, got " + report);
            }
            ExecutorDependencyReport.Dependency edge = report.dependencies().get(0);
            if (!edge.from().equals(Collections.singleton(Admission.POOL)) || !edge.to().equals(edge.from())) {
                throw new AssertionError("expected the rejected handoff to select the same pool, got " + edge);
            }
        } finally {
            pool.shutdownNow();
        }
    }
}

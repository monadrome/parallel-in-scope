package verification;

import com.google.common.base.Throwables;
import io.github.monadrome.parallelinscope.BatchOptions;
import io.github.monadrome.parallelinscope.ImmediateResult;
import io.github.monadrome.parallelinscope.Par;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.TaskKey;
import io.github.monadrome.parallelinscope.TaskOptions;
import java.time.Duration;
import java.util.Collections;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;

/** The same nested request runs against each installed artifact. */
final class Admission {
    static final ParId POOL = ParId.of("worker");

    /** Require a successful parent and a rejected child whose body never ran. */
    static ImmediateResult<Integer> nested(ParRuntime runtime, TaskOptions parent, BatchOptions child)
            throws ExecutionException {
        Par par = runtime.par(POOL);
        TaskKey<ImmediateResult<Integer>> key = TaskKey.named("parent");
        AtomicBoolean entered = new AtomicBoolean();
        // The parent occupies the only worker. Buffering the child would strand it until the deadline.
        ImmediateResult<Integer> result = runtime.group("request", Duration.ofSeconds(5))
                .par(key, par, parent, () -> par.map(Collections.singleton(1), value -> {
                            entered.set(true);
                            return value;
                        }, child)
                        .results()
                        .get(0))
                .runAll()
                .resultOf(key)
                .valueOrThrow();
        if (entered.get() || result.failureCause() == null || !result.failureCause().submissionRejected()) {
            throw new AssertionError("expected submission rejection before child entry, got " + result);
        }
        return result;
    }

    static void checkRejection(ImmediateResult<?> result, Throwable failure) {
        if (failure != result.failureCause().cause()
                || !(Throwables.getRootCause(failure) instanceof RejectedExecutionException)) {
            throw new AssertionError("expected the stored failure to carry the executor rejection", failure);
        }
    }
}

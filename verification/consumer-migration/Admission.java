package verification;

import com.google.common.base.Throwables;
import io.github.monadrome.parallelinscope.ImmediateResult;
import io.github.monadrome.parallelinscope.Par;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.TaskBatchResult;
import io.github.monadrome.parallelinscope.TaskKey;
import io.github.monadrome.parallelinscope.TaskOptions;
import java.time.Duration;
import java.util.Collection;
import java.util.Collections;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;

/** The same nested request runs against each installed artifact. */
final class Admission {
    static final ParId POOL = ParId.of("worker");

    /** Each version submits the same child through its own batch API. */
    @FunctionalInterface
    interface Child {
        TaskBatchResult<Integer> run(Par par, Collection<Integer> inputs, Function<Integer, Integer> mapper);
    }

    /** Require a successful parent and a rejected child whose body never ran. */
    static ImmediateResult<Integer> nested(ParRuntime runtime, TaskOptions parent, Child child)
            throws ExecutionException {
        Par par = runtime.par(POOL);
        TaskKey<ImmediateResult<Integer>> key = TaskKey.named("parent");
        AtomicBoolean entered = new AtomicBoolean();
        Function<Integer, Integer> mapper = value -> {
            entered.set(true);
            return value;
        };
        // The parent occupies the only worker. Buffering the child would strand it until the deadline.
        ImmediateResult<Integer> result = runtime.group("request", Duration.ofSeconds(5))
                .par(key, par, parent, () -> child.run(par, Collections.singleton(1), mapper).results().get(0))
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

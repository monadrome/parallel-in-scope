package io.github.monadrome.parallelinscope.benchmarks;

import static com.google.common.base.Preconditions.checkArgument;
import static com.google.common.base.Verify.verify;
import static com.google.common.collect.ImmutableList.toImmutableList;
import static io.github.monadrome.parallelinscope.benchmarks.BenchmarkRuntime.TIMEOUT;

import com.alibaba.ttl.TransmittableThreadLocal;
import com.google.common.collect.ImmutableList;
import io.github.monadrome.parallelinscope.BatchOptions;
import io.github.monadrome.parallelinscope.ContextExecutors;
import io.github.monadrome.parallelinscope.TaskBatchResult;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;
import org.openjdk.jmh.annotations.Warmup;

/** TTL capture, replay and restoration in callbacks and in a full batch. */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(2)
@State(Scope.Thread)
public class ContextBenchmark {
    private static final ImmutableList<Integer> INPUT =
            IntStream.range(0, 32).boxed().collect(toImmutableList());
    private static final BatchOptions OPTIONS =
            BatchOptions.timeout("context", TIMEOUT).parallelism(4);

    @Param({"0", "1", "8"})
    public int bindings;

    private ImmutableList<TransmittableThreadLocal<Integer>> locals;
    private Executor direct;
    private Executor registered;
    private int observed;

    @Setup
    public void install() {
        checkArgument(bindings >= 0, "expected nonnegative bindings, got %s", bindings);
        ImmutableList.Builder<TransmittableThreadLocal<Integer>> builder =
                ImmutableList.builderWithExpectedSize(bindings);
        for (int i = 0; i < bindings; i++) {
            // A new pool worker must see the replayed binding even on its first task.
            TransmittableThreadLocal<Integer> local = new TransmittableThreadLocal<Integer>() {
                @Override
                protected Integer childValue(Integer parentValue) {
                    return -1;
                }
            };
            local.set(1);
            builder.add(local);
        }
        locals = builder.build();
        registered = ContextExecutors.registrationContextExecutor();
        direct = ContextExecutors.directContextExecutor();
        locals.forEach(local -> local.set(2));
    }

    @TearDown
    public void clear() {
        locals.forEach(TransmittableThreadLocal::remove);
    }

    private int current() {
        return locals.isEmpty() ? 0 : locals.get(0).get();
    }

    private void callback() {
        observed = current();
        if (!locals.isEmpty()) {
            locals.get(0).set(3);
        }
    }

    @Benchmark
    public Executor capture() {
        return ContextExecutors.registrationContextExecutor();
    }

    @Benchmark
    public int registrationCallback() {
        return runCallback(registered, 1);
    }

    @Benchmark
    public int directCallback() {
        return runCallback(direct, 2);
    }

    private int runCallback(Executor executor, int expected) {
        observed = -1;
        executor.execute(this::callback);
        verify(observed == (bindings == 0 ? 0 : expected), "callback missing or context lost");
        verify(current() == (bindings == 0 ? 0 : 2), "caller context was not restored");
        return observed;
    }

    @Benchmark
    @OutputTimeUnit(TimeUnit.MICROSECONDS)
    public TaskBatchResult<Integer> mapWithContext(BenchmarkRuntime trial) {
        return trial.worker()
                .map(
                        INPUT,
                        value -> {
                            int captured = current();
                            verify(captured == (bindings == 0 ? 0 : 2), "batch context was lost");
                            return value + captured;
                        },
                        OPTIONS)
                .orThrow();
    }
}

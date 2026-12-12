package io.github.monadrome.parallelinscope.benchmarks;

import static com.google.common.base.Preconditions.checkArgument;
import static com.google.common.base.Verify.verify;
import static com.google.common.collect.ImmutableList.toImmutableList;

import com.google.common.collect.ImmutableList;
import com.google.common.util.concurrent.MoreExecutors;
import io.github.monadrome.parallelinscope.BatchOptions;
import io.github.monadrome.parallelinscope.Par;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.TaskBatchResult;
import io.github.monadrome.parallelinscope.TaskGroupResult;
import io.github.monadrome.parallelinscope.TaskKey;
import java.time.Duration;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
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

/** One successful synchronous scope per operation, sharing a runtime across callers. */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(2)
@State(Scope.Benchmark)
public class ScopeBenchmark {
    private static final Duration TIMEOUT = Duration.ofSeconds(30);
    private static final TaskKey<Integer> LEFT = TaskKey.named("left");
    private static final TaskKey<Integer> RIGHT = TaskKey.named("right");

    public enum Execution {
        DIRECT,
        FIXED
    }

    @Param
    public Execution execution;

    private ExecutorService executor;
    private ParRuntime runtime;
    private Par par;

    @Setup
    public void open() {
        executor = execution == Execution.DIRECT
                ? MoreExecutors.newDirectExecutorService()
                : Executors.newFixedThreadPool(4);
        ParId id = ParId.of("worker");
        runtime = ParRuntime.builder().register(id, executor).build();
        par = runtime.par(id);
    }

    @TearDown
    public void close() throws InterruptedException {
        try {
            runtime.close();
            verify(runtime.awaitQuiescence(TIMEOUT), "runtime did not drain");
        } finally {
            verify(MoreExecutors.shutdownAndAwaitTermination(executor, TIMEOUT), "executor did not stop");
        }
    }

    /** Only map trials vary the input size and admission window. */
    @State(Scope.Benchmark)
    public static class Batch {
        @Param({"1", "32", "256"})
        public int size;

        @Param("4")
        public int parallelism;

        private ImmutableList<Integer> input;
        private BatchOptions options;

        @Setup
        public void prepare() {
            checkArgument(size > 0, "expected a nonempty batch, got %s elements", size);
            input = IntStream.range(0, size).boxed().collect(toImmutableList());
            options = BatchOptions.timeout("map", TIMEOUT).parallelism(parallelism);
        }
    }

    @Benchmark
    public TaskBatchResult<Integer> map(Batch batch) {
        return par.map(batch.input, Function.identity(), batch.options).orThrow();
    }

    @Benchmark
    public TaskGroupResult<Void> runAll() {
        return runtime.group("pair", TIMEOUT)
                .par(LEFT, par, () -> 1)
                .par(RIGHT, par, () -> 2)
                .runAll()
                .orThrow();
    }
}

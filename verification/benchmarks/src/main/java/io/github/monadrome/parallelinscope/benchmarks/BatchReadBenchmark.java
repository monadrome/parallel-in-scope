package io.github.monadrome.parallelinscope.benchmarks;

import static com.google.common.base.Preconditions.checkArgument;
import static com.google.common.base.Verify.verify;
import static com.google.common.collect.ImmutableList.toImmutableList;
import static io.github.monadrome.parallelinscope.benchmarks.BenchmarkRuntime.TIMEOUT;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.util.concurrent.MoreExecutors;
import io.github.monadrome.parallelinscope.BatchOptions;
import io.github.monadrome.parallelinscope.ImmediateResult;
import io.github.monadrome.parallelinscope.JoinPolicy;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.TaskBatchResult;
import io.github.monadrome.parallelinscope.TaskExitObservation;
import io.github.monadrome.parallelinscope.TaskTermination;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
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
import org.openjdk.jmh.annotations.Warmup;

/** Reads of frozen batches after task execution, cleanup and executor shutdown. */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(2)
@State(Scope.Benchmark)
public class BatchReadBenchmark {
    @Param({"1", "32", "256"})
    public int size;

    private TaskBatchResult<Integer> batch;
    private TaskBatchResult<Integer> failed;

    @Setup
    public void prepare() throws InterruptedException {
        checkArgument(size > 0, "expected a nonempty batch, got %s elements", size);
        ExecutorService executor = MoreExecutors.newDirectExecutorService();
        ParId id = ParId.of("reader");
        ParRuntime runtime = ParRuntime.builder().register(id, executor).build();
        try {
            ImmutableList<Integer> input = IntStream.range(0, size).boxed().collect(toImmutableList());
            BatchOptions options = BatchOptions.timeout("read", TIMEOUT);
            batch = runtime.par(id)
                    .batch(options)
                    .map(input, Function.identity())
                    .runAll()
                    .orThrow();
            verify(batch.executionExitConfirmed() && !batch.completions().contains(null), "missing final observation");
            IllegalArgumentException failure = new IllegalArgumentException("last element");
            failed = runtime.par(id)
                    .batch(options.joinPolicy(JoinPolicy.AWAIT_ALL))
                    .map(input, value -> {
                        if (value == size - 1) {
                            throw failure;
                        }
                        return value;
                    })
                    .runAll();
            verify(failed.termination().failure() == failure, "missing final failure");
        } finally {
            BenchmarkRuntime.drain(runtime, executor);
        }
    }

    @Benchmark
    public TaskBatchResult<Integer> orThrow() {
        return batch.orThrow();
    }

    @Benchmark
    public Optional<ImmediateResult<Integer>> failedTaskResult() {
        return batch.failedTaskResult();
    }

    @Benchmark
    public Optional<ImmediateResult<Integer>> failureAtEnd() {
        return failed.failedTaskResult();
    }

    @Benchmark
    public IllegalArgumentException rethrowFailure() {
        try {
            failed.orThrow();
            throw new AssertionError("missing final failure");
        } catch (IllegalArgumentException expected) {
            return expected;
        }
    }

    @Benchmark
    public List<Integer> valuesOrThrow() {
        return batch.valuesOrThrow();
    }

    @Benchmark
    public ImmutableMap<TaskTermination.Kind, Integer> counts() {
        return batch.terminationKindCounts();
    }

    @Benchmark
    public ImmutableMap<TaskTermination.Kind, Integer> failureCounts() {
        return failed.terminationKindCounts();
    }

    @Benchmark
    public String report() {
        return batch.reportString();
    }

    @Benchmark
    public String failureReport() {
        return failed.reportString();
    }

    @Benchmark
    public long totalExecutionNanos() {
        long nanos = 0;
        for (TaskExitObservation<Integer> completion : batch.completions()) {
            nanos += completion.executionTime().toNanos();
        }
        return nanos;
    }
}

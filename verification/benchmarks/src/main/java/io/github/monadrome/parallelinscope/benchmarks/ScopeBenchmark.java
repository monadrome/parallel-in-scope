package io.github.monadrome.parallelinscope.benchmarks;

import static com.google.common.base.Preconditions.checkArgument;
import static com.google.common.base.Verify.verify;
import static com.google.common.collect.ImmutableList.toImmutableList;
import static io.github.monadrome.parallelinscope.benchmarks.BenchmarkRuntime.TIMEOUT;

import com.google.common.collect.ImmutableList;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.SettableFuture;
import io.github.monadrome.parallelinscope.BatchOptions;
import io.github.monadrome.parallelinscope.BatchRaceResult;
import io.github.monadrome.parallelinscope.GroupStep;
import io.github.monadrome.parallelinscope.Par;
import io.github.monadrome.parallelinscope.TaskBatchResult;
import io.github.monadrome.parallelinscope.TaskGroupResult;
import io.github.monadrome.parallelinscope.TaskKey;
import io.github.monadrome.parallelinscope.TaskOptions;
import java.util.List;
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

/** One successful synchronous scope per operation, sharing a runtime across callers. */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(2)
@State(Scope.Benchmark)
public class ScopeBenchmark {
    private static final TaskKey<Integer> LEFT = TaskKey.named("left");
    private static final TaskKey<Integer> RIGHT = TaskKey.named("right");
    private static final TaskKey<Integer> SUM = TaskKey.named("sum");
    private static final BatchOptions OPTIONS =
            BatchOptions.timeout("batch", TIMEOUT).parallelism(4);
    private static final ImmutableList<Integer> CANDIDATES =
            IntStream.range(0, 32).boxed().collect(toImmutableList());

    /** Nonempty batches share one input and window for both forms of map. */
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

    @State(Scope.Benchmark)
    public static class Race {
        @Param({"1", "8", "32"})
        public int winners;
    }

    @State(Scope.Benchmark)
    public static class Members {
        @Param({"8", "64"})
        public int count;

        private ImmutableList<TaskKey<Integer>> keys;

        @Setup
        public void prepare() {
            checkArgument(count > 0, "expected a nonempty group, got %s members", count);
            keys = IntStream.range(0, count)
                    .mapToObj(i -> TaskKey.<Integer>named("task-" + i))
                    .collect(toImmutableList());
        }
    }

    @Benchmark
    public TaskBatchResult<Integer> map(BenchmarkRuntime trial, Batch batch) {
        return trial.worker()
                .batch(batch.options)
                .map(batch.input, Function.identity())
                .runAll()
                .orThrow();
    }

    @Benchmark
    public Integer mapAndCombine(BenchmarkRuntime trial, Batch batch) {
        Par par = trial.worker();
        return par.batch(batch.options)
                .map(batch.input, Function.identity())
                .combine(par, List::size)
                .runAll()
                .terminalValueOrThrow();
    }

    @Benchmark
    public BatchRaceResult<Integer> raceK(BenchmarkRuntime trial, Race race) {
        BatchRaceResult<Integer> result = trial.worker()
                .batch(OPTIONS)
                .map(CANDIDATES, Function.identity())
                .raceK(race.winners);
        verify(result.termination().successful() && result.winnerIndices().size() == race.winners, "quorum missed");
        return result;
    }

    @Benchmark
    public TaskGroupResult<Void> runAll(BenchmarkRuntime trial) {
        Par par = trial.worker();
        return par.runtime()
                .group("pair", TIMEOUT)
                .par(LEFT, par, () -> 1)
                .par(RIGHT, par, () -> 2)
                .runAll()
                .orThrow();
    }

    @Benchmark
    public TaskGroupResult<Void> fanOut(BenchmarkRuntime trial, Members members) {
        Par par = trial.worker();
        GroupStep group = par.runtime().group("fan-out", TIMEOUT).par(members.keys.get(0), par, () -> 1);
        for (int i = 1; i < members.count; i++) {
            group = group.par(members.keys.get(i), par, () -> 1);
        }
        return group.runAll().orThrow();
    }

    @Benchmark
    public Integer combine(BenchmarkRuntime trial) {
        Par par = trial.worker();
        return par.runtime()
                .group("combine", TIMEOUT)
                .par(LEFT, par, () -> 1)
                .par(RIGHT, par, TaskOptions.inheritTimeout(), () -> 2)
                .combine(SUM, par, values -> values.valueOf(LEFT) + values.valueOf(RIGHT))
                .runAll()
                .terminalValueOrThrow();
    }

    @Benchmark
    public TaskGroupResult<Void> adoptReady(BenchmarkRuntime trial) {
        Par par = trial.worker();
        return par.runtime()
                .group("ready", TIMEOUT)
                .adopt(LEFT, Futures.immediateFuture(1))
                .par(RIGHT, par, () -> 2)
                .runAll()
                .orThrow();
    }

    @Benchmark
    public TaskGroupResult<Void> adoptPending(BenchmarkRuntime trial) {
        Par par = trial.worker();
        SettableFuture<Integer> source = SettableFuture.create();
        // The producer completes the source only after this group's adoption has been installed.
        return par.runtime()
                .group("pending", TIMEOUT)
                .adopt(LEFT, par, source)
                .par(RIGHT, par, () -> {
                    source.set(1);
                    return 2;
                })
                .runAll()
                .orThrow();
    }
}

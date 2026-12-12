package io.github.monadrome.parallelinscope.benchmarks;

import static com.google.common.base.Preconditions.checkArgument;
import static com.google.common.base.Verify.verify;
import static com.google.common.collect.ImmutableList.toImmutableList;

import com.google.common.collect.ImmutableList;
import com.google.common.util.concurrent.Futures;
import io.github.monadrome.parallelinscope.GroupStep;
import io.github.monadrome.parallelinscope.GroupValues;
import io.github.monadrome.parallelinscope.ImmediateResult;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.TaskGroupResult;
import io.github.monadrome.parallelinscope.TaskKey;
import java.time.Duration;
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
import org.openjdk.jmh.annotations.Warmup;

/** One read of a frozen group, cycling through every declaration position on each caller. */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(2)
@State(Scope.Thread)
public class GroupLookupBenchmark {
    @Param({"2", "16", "128"})
    public int members;

    private ImmutableList<TaskKey<Integer>> keys;
    private ImmutableList<String> names;
    private TaskGroupResult<Void> result;
    private GroupValues values;
    private int position;

    @Setup
    public void prepare() throws InterruptedException {
        checkArgument(members > 0, "expected a nonempty group, got %s members", members);
        keys = IntStream.range(0, members)
                .mapToObj(i -> TaskKey.<Integer>named("member-" + i))
                .collect(toImmutableList());
        // Equal but distinct strings exercise dynamic names without allocating in the timed read.
        names = keys.stream().map(key -> new String(key.name())).collect(toImmutableList());
        Duration timeout = Duration.ofSeconds(30);
        ParRuntime runtime = ParRuntime.builder().build();
        try (ParRuntime ignored = runtime) {
            GroupStep group = runtime.group("lookup", timeout).adopt(keys.get(0), Futures.immediateFuture(0));
            for (int i = 1; i < members; i++) {
                group = group.adopt(keys.get(i), Futures.immediateFuture(i));
            }
            result = group.runAll();
            values = result.valuesOrThrow();
        }
        verify(runtime.awaitQuiescence(timeout), "runtime did not drain");
    }

    private int nextPosition() {
        int current = position;
        position = current + 1 == members ? 0 : current + 1;
        return current;
    }

    @Benchmark
    public ImmediateResult<?> resultByName() {
        return result.resultOf(names.get(nextPosition()));
    }

    @Benchmark
    public ImmediateResult<Integer> resultByKey() {
        return result.resultOf(keys.get(nextPosition()));
    }

    @Benchmark
    public Object valueByName() {
        return values.valueOf(names.get(nextPosition()));
    }
}

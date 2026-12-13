package io.github.monadrome.parallelinscope.benchmarks;

import static com.google.common.base.Preconditions.checkArgument;
import static com.google.common.base.Verify.verify;
import static com.google.common.collect.ImmutableList.toImmutableList;
import static io.github.monadrome.parallelinscope.benchmarks.BenchmarkRuntime.TIMEOUT;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import io.github.monadrome.parallelinscope.GroupStep;
import io.github.monadrome.parallelinscope.GroupValues;
import io.github.monadrome.parallelinscope.ImmediateResult;
import io.github.monadrome.parallelinscope.JoinPolicy;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.TaskExitObservation;
import io.github.monadrome.parallelinscope.TaskGroupResult;
import io.github.monadrome.parallelinscope.TaskKey;
import io.github.monadrome.parallelinscope.TaskTermination;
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

/** Reads of a frozen group, cycling through every position for single-member lookups. */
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
    private TaskGroupResult<Void> failed;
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
        ParRuntime runtime = ParRuntime.builder().build();
        try (ParRuntime ignored = runtime) {
            result = complete(runtime, Futures.immediateFuture(0));
            values = result.valuesOrThrow();
            verify(result.executionExitConfirmed() && result.members().size() == members, "incomplete group");
            IllegalArgumentException failure = new IllegalArgumentException("first member");
            failed = complete(runtime, Futures.immediateFailedFuture(failure));
            verify(failed.termination().failure() == failure, "missing first failure");
        }
        verify(runtime.awaitQuiescence(TIMEOUT), "runtime did not drain");
    }

    private TaskGroupResult<Void> complete(ParRuntime runtime, ListenableFuture<Integer> first) {
        GroupStep group = runtime.group("lookup", TIMEOUT)
                .joinPolicy(JoinPolicy.AWAIT_ALL)
                .adopt(keys.get(0), first);
        for (int i = 1; i < members; i++) {
            group = group.adopt(keys.get(i), Futures.immediateFuture(i));
        }
        return group.runAll();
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

    @Benchmark
    public Integer valueByKey() {
        return values.valueOf(keys.get(nextPosition()));
    }

    @Benchmark
    public Object valueByPosition() {
        return values.valueAt(nextPosition());
    }

    @Benchmark
    public ImmediateResult<?> resultByPosition() {
        return result.resultAt(nextPosition());
    }

    @Benchmark
    public ImmutableMap<TaskTermination.Kind, Integer> counts() {
        return result.terminationKindCounts();
    }

    @Benchmark
    public ImmutableMap<TaskTermination.Kind, Integer> failureCounts() {
        return failed.terminationKindCounts();
    }

    @Benchmark
    public String report() {
        return result.reportString();
    }

    @Benchmark
    public long totalMemberNanos() {
        long nanos = 0;
        for (TaskExitObservation<?> member : result.members().values()) {
            nanos += member.totalTime().toNanos();
        }
        return nanos;
    }
}

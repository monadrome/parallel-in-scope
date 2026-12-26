package io.github.monadrome.parallelinscope.benchmarks;

import static com.google.common.base.Preconditions.checkArgument;
import static com.google.common.base.Verify.verify;
import static io.github.monadrome.parallelinscope.benchmarks.BenchmarkRuntime.TIMEOUT;

import io.github.monadrome.parallelinscope.GroupValues;
import io.github.monadrome.parallelinscope.Par;
import io.github.monadrome.parallelinscope.ScopeContext;
import io.github.monadrome.parallelinscope.ScopeLocal;
import io.github.monadrome.parallelinscope.TaskKey;
import io.github.monadrome.parallelinscope.TaskOptions;
import java.util.concurrent.TimeUnit;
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

/** Deriving an immutable snapshot or resolving two different member policies in a full group. */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(2)
@State(Scope.Benchmark)
public class ScopeInputsBenchmark {
    private static final ScopeLocal<Integer> TRACE = ScopeLocal.named("trace");
    private static final ScopeLocal<Integer> TENANT = ScopeLocal.named("tenant");
    private static final ScopeLocal<Integer> CURRENCY = ScopeLocal.named("currency");
    private static final TaskKey<Integer> AUDIT = TaskKey.named("audit");
    private static final TaskKey<Integer> STATS = TaskKey.named("stats");
    private static final TaskOptions ONLY_TRACE = TaskOptions.inheritTimeout().inheritOnly(TRACE);
    private static final TaskOptions NO_TENANT =
            TaskOptions.inheritTimeout().inheritExcept(TENANT).binding(TRACE, 4);

    @Param({"3", "8", "32"})
    public int bindings;

    private ScopeContext request;

    @Setup
    public void setup() {
        checkArgument(bindings >= 3, "expected at least three bindings, got %s", bindings);
        request = ScopeContext.empty().with(TRACE, 1).with(TENANT, 10).with(CURRENCY, 100);
        for (int i = 3; i < bindings; i++) {
            request = request.with(ScopeLocal.named("input-" + i), i);
        }
    }

    @Benchmark
    public ScopeContext selectOne() {
        return request.select(TRACE);
    }

    @Benchmark
    public ScopeContext omitOne() {
        return request.without(TENANT);
    }

    @Benchmark
    public ScopeContext replaceOne() {
        return request.with(TRACE, 4);
    }

    @Benchmark
    @OutputTimeUnit(TimeUnit.MICROSECONDS)
    public GroupValues group(BenchmarkRuntime runtime) {
        Par par = runtime.worker();
        GroupValues values = par.runtime()
                .group("order", TIMEOUT)
                .baseContext(request)
                .par(AUDIT, par, ONLY_TRACE, ScopeInputsBenchmark::readInputs)
                .par(STATS, par, NO_TENANT, ScopeInputsBenchmark::readInputs)
                .runAll()
                .valuesOrThrow();
        verify(values.valueOf(AUDIT) == 1 && values.valueOf(STATS) == 104, "unexpected group inputs");
        return values;
    }

    private static int readInputs() {
        return TRACE.get() + TENANT.find().orElse(0) + CURRENCY.find().orElse(0);
    }
}

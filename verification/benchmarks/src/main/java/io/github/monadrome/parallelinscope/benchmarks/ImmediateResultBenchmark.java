package io.github.monadrome.parallelinscope.benchmarks;

import com.google.common.util.concurrent.ListenableFuture;
import io.github.monadrome.parallelinscope.CancellationReason;
import io.github.monadrome.parallelinscope.FailureCause;
import io.github.monadrome.parallelinscope.ImmediateResult;
import java.util.concurrent.CancellationException;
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

/** Branch dispatch and Guava adaptation on a frozen single-task outcome. */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(2)
@State(Scope.Benchmark)
public class ImmediateResultBenchmark {
    public enum Outcome {
        VALUE,
        NULL_VALUE,
        FAILED,
        CANCELLED
    }

    @Param
    public Outcome outcome;

    private ImmediateResult<Integer> result;

    @Setup
    public void prepare() {
        switch (outcome) {
            case VALUE:
                result = ImmediateResult.succeeded(1);
                break;
            case NULL_VALUE:
                result = ImmediateResult.succeeded(null);
                break;
            case FAILED:
                result = ImmediateResult.failed(FailureCause.userCodeFailure(new IllegalArgumentException()));
                break;
            case CANCELLED:
                result = ImmediateResult.cancelled(CancellationReason.cancelledByCaller(), new CancellationException());
                break;
            default:
                throw new AssertionError(outcome);
        }
    }

    @Benchmark
    public int fold() {
        return result.fold(value -> value == null ? 0 : value, failure -> -1, cancellation -> -2);
    }

    @Benchmark
    public ListenableFuture<Integer> asFuture() {
        return result.asFuture();
    }

    @Benchmark
    public String diagnostic() {
        return result.toString();
    }
}

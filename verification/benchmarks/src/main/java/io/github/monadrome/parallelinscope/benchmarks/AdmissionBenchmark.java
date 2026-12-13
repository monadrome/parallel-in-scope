package io.github.monadrome.parallelinscope.benchmarks;

import static com.google.common.base.Verify.verify;
import static io.github.monadrome.parallelinscope.benchmarks.BenchmarkRuntime.TIMEOUT;

import com.google.common.collect.ImmutableList;
import io.github.monadrome.parallelinscope.BatchOptions;
import io.github.monadrome.parallelinscope.FailureCause;
import io.github.monadrome.parallelinscope.Par;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.SubmissionAwareBlockingQueue;
import io.github.monadrome.parallelinscope.TaskBatchResult;
import java.util.concurrent.ThreadPoolExecutor;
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
import org.openjdk.jmh.annotations.TearDown;
import org.openjdk.jmh.annotations.Warmup;

/** One single-element batch on a prestarted pool with the core submission-aware queue. */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(2)
@State(Scope.Thread)
public class AdmissionBenchmark {
    private static final ImmutableList<Integer> INPUT = ImmutableList.of(1);

    public enum Admission {
        QUEUE,
        REJECT,
        CALLER_RUNS
    }

    @Param
    public Admission admission;

    private ThreadPoolExecutor executor;
    private Par par;
    private BatchOptions options;

    @Setup
    public void open() {
        // At maximum worker count a refused offer goes directly to the selected handler,
        // even when the worker is idle. No timing-dependent saturation loop is necessary.
        executor = new ThreadPoolExecutor(
                1,
                1,
                0,
                TimeUnit.MILLISECONDS,
                new SubmissionAwareBlockingQueue<>(1),
                admission == Admission.CALLER_RUNS
                        ? new ThreadPoolExecutor.CallerRunsPolicy()
                        : new ThreadPoolExecutor.AbortPolicy());
        verify(executor.prestartCoreThread(), "missing worker");
        ParId id = ParId.of("queue");
        par = ParRuntime.builder().register(id, executor).build().par(id);
        options = BatchOptions.timeout("admission", TIMEOUT).rejectEnqueue(admission != Admission.QUEUE);
    }

    @TearDown
    public void close() throws InterruptedException {
        BenchmarkRuntime.drain(par.runtime(), executor);
    }

    @Benchmark
    public TaskBatchResult<Boolean> submit() {
        Thread submitting = Thread.currentThread();
        TaskBatchResult<Boolean> result = par.map(INPUT, ignored -> Thread.currentThread() == submitting, options);
        if (admission == Admission.REJECT) {
            verify(
                    result.termination().failureCause().kind() == FailureCause.Kind.SUBMISSION_REJECTED,
                    "missing submission rejection");
        } else {
            verify(result.valuesOrThrow().get(0) == (admission == Admission.CALLER_RUNS), "wrong executing thread");
        }
        return result;
    }
}

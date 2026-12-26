package io.github.monadrome.parallelinscope.benchmarks;

import static com.google.common.base.Verify.verify;
import static io.github.monadrome.parallelinscope.benchmarks.BenchmarkRuntime.TIMEOUT;

import com.google.common.collect.ImmutableList;
import com.google.common.util.concurrent.Uninterruptibles;
import io.github.monadrome.parallelinscope.BatchOptions;
import io.github.monadrome.parallelinscope.FailureCause;
import io.github.monadrome.parallelinscope.Par;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.TaskBatchResult;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.SynchronousQueue;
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

/** One single-element batch on a buffered pool or a saturated direct-handoff pool. */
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

    private final CountDownLatch release = new CountDownLatch(1);
    private ThreadPoolExecutor executor;
    private Par par;
    private BatchOptions options;

    @Setup
    public void open() throws InterruptedException {
        executor = new ThreadPoolExecutor(
                1,
                1,
                0,
                TimeUnit.MILLISECONDS,
                admission == Admission.QUEUE ? new ArrayBlockingQueue<>(1) : new SynchronousQueue<>(),
                admission == Admission.CALLER_RUNS
                        ? new ThreadPoolExecutor.CallerRunsPolicy()
                        : new ThreadPoolExecutor.AbortPolicy());
        options = BatchOptions.timeout("admission", TIMEOUT);
        try {
            if (admission == Admission.QUEUE) {
                verify(executor.prestartCoreThread(), "missing worker");
            } else {
                // Hold the only worker so a handoff deterministically reaches the configured handler.
                CountDownLatch busy = new CountDownLatch(1);
                executor.execute(() -> {
                    busy.countDown();
                    Uninterruptibles.awaitUninterruptibly(release);
                });
                verify(busy.await(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS), "worker did not start");
            }
            ParId id = ParId.of("queue");
            par = ParRuntime.builder().register(id, executor).build().par(id);
        } catch (InterruptedException | RuntimeException | Error failure) {
            release.countDown();
            executor.shutdownNow();
            throw failure;
        }
    }

    @TearDown
    public void close() throws InterruptedException {
        release.countDown();
        BenchmarkRuntime.drain(par.runtime(), executor);
    }

    @Benchmark
    public TaskBatchResult<Boolean> submit() {
        Thread submitting = Thread.currentThread();
        TaskBatchResult<Boolean> result = par.batch(options)
                .map(INPUT, ignored -> Thread.currentThread() == submitting)
                .runAll();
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

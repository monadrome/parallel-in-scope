package io.github.monadrome.parallelinscope.benchmarks;

import static com.google.common.base.Verify.verify;
import static io.github.monadrome.parallelinscope.benchmarks.BenchmarkRuntime.TIMEOUT;

import com.google.common.collect.ImmutableList;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.MoreExecutors;
import com.google.common.util.concurrent.SettableFuture;
import io.github.monadrome.parallelinscope.BatchOptions;
import io.github.monadrome.parallelinscope.CancellationReason;
import io.github.monadrome.parallelinscope.Checkpoints;
import io.github.monadrome.parallelinscope.ExecutorDependencyReport;
import io.github.monadrome.parallelinscope.Par;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.ParRuntimeSnapshot;
import io.github.monadrome.parallelinscope.TaskBatchResult;
import io.github.monadrome.parallelinscope.TaskGroupResult;
import io.github.monadrome.parallelinscope.TaskKey;
import io.github.monadrome.parallelinscope.TaskOptions;
import java.time.Duration;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;
import org.openjdk.jmh.annotations.Warmup;

/** Runtime lifecycle, nested admissions across pools, and reads of the resulting diagnostics. */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(2)
@State(Scope.Benchmark)
public class RuntimeBenchmark {
    private static final ParId OUTER = ParId.of("outer");
    private static final ParId INNER = ParId.of("inner");
    private static final TaskKey<Integer> CHILD = TaskKey.named("child");
    private static final ImmutableList<Integer> ONE = ImmutableList.of(1);
    private static final BatchOptions PARENT = BatchOptions.timeout("parent", TIMEOUT);
    private static final BatchOptions NESTED = BatchOptions.inheritTimeout("nested");
    private static final TaskOptions CHILD_BUDGET = TaskOptions.timeout(Duration.ofSeconds(10));
    private static final Duration DEADLINE = Duration.ofMillis(1);

    private ExecutorService callers;
    private ExecutorService workers;
    private ParRuntime runtime;
    private Par outer;
    private Par inner;

    @Setup
    public void open() {
        callers = Executors.newFixedThreadPool(2);
        workers = Executors.newFixedThreadPool(2);
        runtime = newRuntime();
        outer = runtime.defaultPar();
        inner = runtime.par(INNER);
        // Record opposite dependencies sequentially. Timed callers only select inner from outer.
        nested(outer, inner);
        nested(inner, outer);
        ExecutorDependencyReport.Component component =
                runtime.executorDependencyReport().cyclicComponents().get(0);
        verify(component.cycle().size() == 2 && component.members().size() == 2, "missing two-pool dependency cycle");
    }

    private ParRuntime newRuntime() {
        return ParRuntime.builder()
                .register(OUTER, callers)
                .register(INNER, workers)
                .defaultPar(OUTER)
                .build();
    }

    @TearDown
    public void close() throws InterruptedException {
        try {
            BenchmarkRuntime.drain(runtime, callers);
        } finally {
            verify(MoreExecutors.shutdownAndAwaitTermination(workers, TIMEOUT), "workers did not stop");
        }
    }

    @Benchmark
    public ParRuntimeSnapshot buildAndClose() throws InterruptedException {
        ParRuntime fresh = newRuntime();
        fresh.close();
        verify(fresh.awaitQuiescence(TIMEOUT), "fresh runtime did not drain");
        return fresh.snapshot();
    }

    @Benchmark
    @OutputTimeUnit(TimeUnit.NANOSECONDS)
    public ParRuntimeSnapshot snapshot() {
        return runtime.snapshot();
    }

    // Keep the JMH selector stable for comparisons with earlier revisions.
    @Benchmark
    @OutputTimeUnit(TimeUnit.NANOSECONDS)
    public ExecutorDependencyReport waitReport() {
        return runtime.executorDependencyReport();
    }

    @Benchmark
    @OutputTimeUnit(TimeUnit.NANOSECONDS)
    public Par findWorker() {
        return runtime.find(INNER).get();
    }

    @Benchmark
    public TaskBatchResult<Integer> emptyBatch() {
        return outer.batch(PARENT)
                .map(ImmutableList.<Integer>of(), Function.identity())
                .runAll()
                .orThrow();
    }

    @Benchmark
    public TaskGroupResult<Void> emptyGroup() {
        return runtime.group("empty", TIMEOUT).runAll().orThrow();
    }

    @Benchmark
    public TaskGroupResult<Void> cancelledSource() {
        TaskGroupResult<Void> result = runtime.group("cancelled", TIMEOUT)
                .adopt(CHILD, Futures.immediateCancelledFuture())
                .runAll();
        verify(
                result.termination().cancellationReason().kind() == CancellationReason.Kind.CANCELLED_BY_MEMBER,
                "missing member cancellation");
        return result;
    }

    @Benchmark
    public TaskBatchResult<Integer> nestedBatch() {
        return nested(outer, inner);
    }

    /** A disconnect inside the child reaches it through the parent scope. */
    @Benchmark
    public TaskBatchResult<Integer> cancelNestedBatch() {
        SettableFuture<Void> stop = SettableFuture.create();
        AtomicReference<TaskBatchResult<Integer>> child = new AtomicReference<>();
        TaskBatchResult<Integer> parent = outer.batch(PARENT.cancelOn(stop))
                .map(ONE, value -> {
                    child.set(inner.batch(NESTED)
                            .map(ONE, item -> {
                                stop.set(null);
                                Checkpoints.checkpoint();
                                return item;
                            })
                            .runAll());
                    return value;
                })
                .runAll();
        verify(
                parent.executionExitConfirmed()
                        && parent.termination().cancellationReason().kind()
                                == CancellationReason.Kind.CANCELLED_BY_CALLER
                        && child.get().termination().cancellationReason().kind()
                                == CancellationReason.Kind.CANCELLED_BY_PARENT_SCOPE,
                "missing nested cancellation");
        return parent;
    }

    private static TaskBatchResult<Integer> nested(Par parent, Par child) {
        return parent.batch(PARENT)
                .map(
                        ONE,
                        value -> child.batch(NESTED)
                                .map(ONE, Function.identity())
                                .runAll()
                                .valuesOrThrow()
                                .get(0))
                .runAll()
                .orThrow();
    }

    @Benchmark
    public TaskBatchResult<Integer> nestedGroup() {
        return outer.batch(PARENT)
                .map(
                        ONE,
                        value -> runtime.groupInheriting("nested")
                                .par(CHILD, inner, CHILD_BUDGET, () -> value)
                                .runAll()
                                .valuesOrThrow()
                                .valueOf(CHILD))
                .runAll()
                .orThrow();
    }

    /** Includes the requested wait and timer scheduling. No source can win a race with the timer. */
    @Benchmark
    public TaskGroupResult<Void> expirePendingSource() {
        SettableFuture<Integer> source = SettableFuture.create();
        TaskGroupResult<Void> result = runtime.group("expiry", DEADLINE)
                .closeGrace(TIMEOUT)
                .adopt(CHILD, source)
                .runAll();
        verify(
                result.termination().cancellationReason().kind() == CancellationReason.Kind.DEADLINE_EXCEEDED
                        && source.isCancelled(),
                "deadline did not cancel the adopted source");
        return result;
    }
}

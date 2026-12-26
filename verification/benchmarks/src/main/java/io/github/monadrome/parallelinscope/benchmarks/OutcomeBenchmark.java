package io.github.monadrome.parallelinscope.benchmarks;

import static com.google.common.base.Verify.verify;
import static io.github.monadrome.parallelinscope.benchmarks.BenchmarkRuntime.TIMEOUT;

import com.google.common.collect.ImmutableList;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.SettableFuture;
import io.github.monadrome.parallelinscope.BatchCombinedResult;
import io.github.monadrome.parallelinscope.BatchOptions;
import io.github.monadrome.parallelinscope.BatchRaceResult;
import io.github.monadrome.parallelinscope.CancellationReason;
import io.github.monadrome.parallelinscope.Checkpoints;
import io.github.monadrome.parallelinscope.JoinPolicy;
import io.github.monadrome.parallelinscope.Par;
import io.github.monadrome.parallelinscope.TaskBatchResult;
import io.github.monadrome.parallelinscope.TaskGroupResult;
import io.github.monadrome.parallelinscope.TaskKey;
import io.github.monadrome.parallelinscope.TaskTermination;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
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

/** Expected non-success outcomes. An unexpected branch fails the trial. */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(2)
@State(Scope.Benchmark)
public class OutcomeBenchmark {
    private static final TaskKey<Integer> FIRST = TaskKey.named("first");
    private static final TaskKey<Integer> SECOND = TaskKey.named("second");
    private static final TaskKey<Integer> TOTAL = TaskKey.named("total");
    private static final ImmutableList<Integer> INPUT = ImmutableList.of(1, 2, 3, 4);
    private static final BatchOptions OPTIONS =
            BatchOptions.timeout("outcome", TIMEOUT).parallelism(1);
    private static final BatchOptions CANCELLED = OPTIONS.cancelOn(Futures.immediateVoidFuture());

    // Reuse the exception so the trial measures propagation without capturing a user stack.
    private static final IllegalStateException FAILURE = new IllegalStateException("expected failure");

    @State(Scope.Benchmark)
    public static class Policy {
        @Param
        public JoinPolicy policy;

        private BatchOptions options;

        @Setup
        public void prepare() {
            options = OPTIONS.joinPolicy(policy);
        }
    }

    /** A complete batch with zero, some or all elements failing independently. */
    @State(Scope.Benchmark)
    public static class IndependentTasks {
        private static final ImmutableList<Integer> ITEMS =
                IntStream.range(0, 32).boxed().collect(ImmutableList.toImmutableList());
        private static final BatchOptions AWAIT_ALL = OPTIONS.parallelism(4).joinPolicy(JoinPolicy.AWAIT_ALL);

        @Param({"0", "4", "32"})
        public int failures;

        @Param({"true", "false"})
        public boolean freshException;

        private int map(int index) {
            if (index < failures) {
                throw freshException ? new IllegalStateException("expected failure") : FAILURE;
            }
            return index;
        }
    }

    @Benchmark
    public TaskBatchResult<Integer> awaitAllBatch(BenchmarkRuntime trial, IndependentTasks tasks) {
        TaskBatchResult<Integer> result = trial.worker()
                .batch(IndependentTasks.AWAIT_ALL)
                .map(IndependentTasks.ITEMS, tasks::map)
                .runAll();
        verify(
                result.executionExitConfirmed() && result.results().size() == IndependentTasks.ITEMS.size(),
                "incomplete batch");
        verify(result.termination().successful() == (tasks.failures == 0), "wrong batch outcome");
        for (int index = 0; index < result.results().size(); index++) {
            TaskTermination<Integer> outcome = result.results().get(index).termination();
            verify(result.completions().get(index).termination() == outcome, "missing or inconsistent observation");
            if (index < tasks.failures) {
                Throwable cause = outcome.failureCause().cause();
                verify(
                        tasks.freshException
                                ? cause instanceof IllegalStateException && cause != FAILURE
                                : cause == FAILURE,
                        "wrong element failure");
            } else {
                verify(outcome.successful() && outcome.value() == index, "wrong element value");
            }
        }
        return result;
    }

    private static int failFirst(int value) {
        if (value == 1) {
            throw FAILURE;
        }
        return value;
    }

    @Benchmark
    public TaskBatchResult<Integer> failedBatch(BenchmarkRuntime trial, Policy policy) {
        TaskBatchResult<Integer> batch = trial.worker()
                .batch(policy.options)
                .map(INPUT, OutcomeBenchmark::failFirst)
                .runAll();
        verify(batch.termination().failure() == FAILURE, "missing element failure");
        // A one-element window keeps every sibling pending until the first failure.
        verify(batch.results().get(1).successful() == (policy.policy == JoinPolicy.AWAIT_ALL), "wrong sibling outcome");
        return batch;
    }

    @Benchmark
    public TaskGroupResult<Integer> failedGroup(BenchmarkRuntime trial, Policy policy) {
        Par par = trial.worker();
        TaskGroupResult<Integer> group = par.runtime()
                .group("failure", TIMEOUT)
                .joinPolicy(policy.policy)
                .par(FIRST, par, () -> failFirst(1))
                .par(SECOND, par, () -> 2)
                .combine(TOTAL, par, values -> 3)
                .runAll();
        verify(group.failedTaskResult().get().throwable() == FAILURE, "missing member failure");
        verify(
                group.terminalResult().termination().kind() == TaskTermination.Kind.CANCELLED,
                "combine was not skipped");
        return group;
    }

    @Benchmark
    public BatchCombinedResult<Integer, Integer> failedCombine(BenchmarkRuntime trial) {
        Par par = trial.worker();
        BatchCombinedResult<Integer, Integer> combined = par.batch(OPTIONS)
                .map(INPUT, Function.identity())
                .<Integer>combine(par, values -> {
                    throw FAILURE;
                })
                .runAll();
        verify(
                combined.batchResult().termination().successful()
                        && combined.terminalResult().throwable() == FAILURE,
                "missing combine failure");
        return combined;
    }

    @Benchmark
    public BatchRaceResult<Integer> unreachableQuorum(BenchmarkRuntime trial) {
        BatchRaceResult<Integer> race = trial.worker()
                .batch(OPTIONS)
                .map(INPUT, OutcomeBenchmark::failFirst)
                .raceK(INPUT.size());
        verify(race.termination().failure() == FAILURE, "expected an impossible quorum");
        return race;
    }

    @Benchmark
    public List<Integer> quorumAfterMiss(BenchmarkRuntime trial) {
        BatchRaceResult<Integer> race = trial.worker()
                .batch(OPTIONS)
                .map(INPUT, OutcomeBenchmark::failFirst)
                .raceK(2);
        verify(race.results().get(0).throwable() == FAILURE, "missing first failure");
        return race.winnerValuesOrThrow();
    }

    @Benchmark
    public TaskBatchResult<Integer> cancelledAtAdmission(BenchmarkRuntime trial) {
        TaskBatchResult<Integer> batch =
                trial.worker().batch(CANCELLED).map(INPUT, Function.identity()).runAll();
        verify(
                batch.termination().cancellationReason().kind() == CancellationReason.Kind.CANCELLED_BY_CALLER,
                "missing admission cancellation");
        return batch;
    }

    @Benchmark
    public TaskGroupResult<Void> cancelActiveMember(BenchmarkRuntime trial) {
        Par par = trial.worker();
        SettableFuture<Void> stop = SettableFuture.create();
        AtomicBoolean aborted = new AtomicBoolean();
        TaskGroupResult<Void> group = par.runtime()
                .group("active", TIMEOUT)
                .cancelOn(stop)
                .par(FIRST, par, () -> {
                    try (Checkpoints.Registration ignored = Checkpoints.onCancellation(() -> aborted.set(true))) {
                        stop.set(null);
                        Checkpoints.checkpoint();
                        return 1;
                    }
                })
                .runAll();
        verify(
                group.termination().cancellationReason().kind() == CancellationReason.Kind.CANCELLED_BY_CALLER
                        && aborted.get(),
                "missing cancellation or abort");
        return group;
    }
}
